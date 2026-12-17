// WebRTC DataChannel v2 — bounded streaming and resumable transfer contract.
// STAGING ONLY: not used by current Android v1 interop. No file bytes pass via
// the signaling service. A new approved QR/DTLS identity is required on reconnect.
import sha256 from "./vendor/sha256.min.mjs";

export const V2 = 2;
export const V2_CHUNK_BYTES = 16 * 1024;
export const V2_WINDOW_BYTES = 256 * 1024;
export const V2_MAX_FILE_BYTES = 8 * 1024 * 1024 * 1024; // arithmetic safe, not a QA claim
const MAX_CONTROL_CHARS = 2048;
const HEX64 = /^[a-f0-9]{64}$/;
const ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
function deferred() {
  let resolve, reject;
  const promise = new Promise((ok, err) => { resolve = ok; reject = err; });
  return { promise, resolve, reject };
}
async function bounded(promise, ms, reason) {
  let timer;
  try {
    return await Promise.race([
      promise, new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error(reason)), ms);
      })
    ]);
  } finally { clearTimeout(timer); }
}
function safeName(name) {
  if (typeof name !== "string") return null;
  const text = name.replaceAll("\\", "/").split("/").pop()
    .replace(/[\x00-\x1f\x7f]/g, "_").trim();
  return text && text !== "." && text !== ".." ? text.slice(0, 120) : null;
}

export function validateV2Manifest(input) {
  if (!input || input.v !== V2 || input.type !== "begin" || !ID.test(input.id) ||
      !safeName(input.name) || !Number.isSafeInteger(input.size) ||
      input.size <= 0 || input.size > V2_MAX_FILE_BYTES ||
      !HEX64.test(input.sha256) ||
      typeof input.mime !== "string" || input.mime.length > 100 ||
      input.chunkSize !== V2_CHUNK_BYTES) {
    throw new Error("invalid_v2_manifest");
  }
  return {
    id: input.id, name: safeName(input.name), size: input.size,
    sha256: input.sha256, mime: input.mime, chunkSize: V2_CHUNK_BYTES
  };
}

export async function hashBlobStreaming(blob, chunkBytes = 256 * 1024) {
  if (!(blob instanceof Blob) || !Number.isSafeInteger(blob.size) ||
      blob.size > V2_MAX_FILE_BYTES) throw new Error("invalid_blob");
  const incremental = sha256.create();
  for (let offset = 0; offset < blob.size; offset += chunkBytes) {
    incremental.update(new Uint8Array(
      await blob.slice(offset, Math.min(offset + chunkBytes, blob.size)).arrayBuffer()
    ));
  }
  return incremental.hex();
}

/**
 * Store contract:
 * open(manifest) -> {offset, async write(bytes, offset), async finalize(), async discard()}
 * - offset is persisted, authoritative and chunk-aligned unless EOF;
 * - write must commit bytes AND metadata before resolving;
 * - finalize verifies the complete SHA256 and returns a Blob;
 * - partials survive network loss; explicit cancel discards.
 */
export class RemoteFileProtocolV2 {
  constructor(channel, { store, onFile = () => {}, onError = () => {},
    onProgress = () => {} } = {}) {
    if (!channel || typeof channel.send !== "function" ||
        !store || typeof store.open !== "function") throw new Error("v2_store_required");
    channel.binaryType = "arraybuffer";
    this.channel = channel;
    this.store = store;
    this.onFile = onFile;
    this.onError = onError;
    this.onProgress = onProgress;
    this.sending = null;
    this.receiving = null;
    this.closed = false;
    this.paused = false;
    this.queue = Promise.resolve();
    this.onMessage = event => {
      // Serialize all asynchronous disk writes; RTC events otherwise race.
      this.queue = this.queue.then(() => this._message(event))
        .catch(error => this._failure(error));
    };
    // A verified, idle channel may close normally after the peer has
    // finished and received the final ACK. Only an in-flight close is a
    // transfer failure; this matches the established v1 semantics.
    this.onClose = () => this._failure(new Error("datachannel_closed"), true);
    channel.addEventListener("message", this.onMessage);
    channel.addEventListener("close", this.onClose);
  }

  _control(type, payload) {
    if (this.closed || this.channel.readyState !== "open") throw new Error("channel_closed");
    const content = JSON.stringify({ v: V2, type, ...payload });
    if (content.length > MAX_CONTROL_CHARS) throw new Error("control_too_large");
    this.channel.send(content);
  }

  _failure(reason, quietIfIdle = false) {
    const error = reason instanceof Error ? reason : new Error(String(reason));
    if (this.closed) return;
    const inFlight = Boolean(this.sending || this.receiving);
    this.closed = true;
    const sending = this.sending;
    this.sending = null;
    sending?.resume.reject(error);
    sending?.complete.reject(error);
    sending?.changed?.resolve();
    // Received journal is retained on network failure, but never marked final.
    this.receiving = null;
    this.channel.removeEventListener("message", this.onMessage);
    this.channel.removeEventListener("close", this.onClose);
    try { if (this.channel.readyState === "open") this.channel.close(); } catch {}
    if (!quietIfIdle || inFlight) this.onError(error);
  }

  async _drain() {
    if (this.channel.bufferedAmount <= V2_WINDOW_BYTES) return;
    this.channel.bufferedAmountLowThreshold = 64 * 1024;
    await bounded(new Promise((resolve, reject) => {
      const cleanup = () => {
        this.channel.removeEventListener("bufferedamountlow", drained);
        this.channel.removeEventListener("close", closed);
      };
      const drained = () => { cleanup(); resolve(); };
      const closed = () => { cleanup(); reject(new Error("channel_closed")); };
      this.channel.addEventListener("bufferedamountlow", drained);
      this.channel.addEventListener("close", closed);
      if (this.channel.bufferedAmount <= 64 * 1024) drained();
    }), 20000, "backpressure_timeout");
  }

  pause() { this.paused = true; }
  resume() { this.paused = false; }

  async _untilAcknowledged(target, sender) {
    while (sender.acked < target) {
      if (this.closed) throw new Error("channel_closed");
      const next = deferred();
      sender.changed = next;
      // The receiver may have acknowledged immediately before registration.
      if (sender.acked < target) await bounded(next.promise, 30000, "checkpoint_timeout");
      else sender.changed = null;
    }
  }

  async sendFile(file, { id = crypto.randomUUID(), sha256: precomputedHash = null } = {}) {
    if (this.closed || this.channel.readyState !== "open") throw new Error("channel_closed");
    if (this.sending) throw new Error("send_already_in_progress");
    if (!(file instanceof Blob) || file.size <= 0 || file.size > V2_MAX_FILE_BYTES) {
      throw new Error("v2_file_limit");
    }
    const manifest = validateV2Manifest({
      v: V2, type: "begin", id, name: file.name || "file.bin",
      mime: /^[\x20-\x7e]{0,100}$/.test(file.type || "") ? file.type || "" : "",
      size: file.size, sha256: precomputedHash || await hashBlobStreaming(file),
      chunkSize: V2_CHUNK_BYTES
    });
    const resume = deferred(), complete = deferred();
    // Avoid unhandled promise rejections while only one phase is awaiting.
    resume.promise.catch(() => {});
    complete.promise.catch(() => {});
    const sender = { manifest, resume, complete, acked: 0, sent: 0, changed: null };
    this.sending = sender;
    try {
      this._control("begin", manifest);
      const offset = await bounded(resume.promise, 20000, "resume_timeout");
      if (!Number.isSafeInteger(offset) || offset < 0 || offset > file.size ||
          (offset !== file.size && offset % V2_CHUNK_BYTES !== 0)) {
        throw new Error("invalid_resume_offset");
      }
      sender.acked = offset;
      sender.sent = offset;
      for (let pos = offset; pos < file.size; pos += V2_CHUNK_BYTES) {
        while (this.paused && !this.closed) await wait(50);
        while (pos - sender.acked >= V2_WINDOW_BYTES) {
          await this._untilAcknowledged(pos - V2_WINDOW_BYTES + 1, sender);
        }
        if (this.closed) throw new Error("channel_closed");
        await this._drain();
        const data = await file.slice(pos, Math.min(pos + V2_CHUNK_BYTES, file.size)).arrayBuffer();
        const bytes = new Uint8Array(data);
        this._control("chunk", {
          id, offset: pos, size: bytes.byteLength, sha256: sha256(bytes)
        });
        this.channel.send(data);
        sender.sent = pos + bytes.byteLength;
        this.onProgress({ direction: "send", stage: "transmit", id,
          transferred: sender.sent, total: file.size });
      }
      await this._untilAcknowledged(file.size, sender);
      this._control("end", { id });
      return await bounded(complete.promise, 120000, "final_ack_timeout");
    } catch (error) {
      if (!this.closed) {
        try { this._control("error", { id, code: String(error.message).slice(0, 60) }); }
        catch {}
      }
      throw error;
    } finally {
      if (this.sending === sender) this.sending = null;
    }
  }

  async _message(event) {
    if (this.closed) return;
    if (typeof event.data !== "string") {
      const current = this.receiving;
      const header = current?.header;
      if (!header) throw new Error("unexpected_binary");
      current.header = null;
      const buffer = event.data instanceof ArrayBuffer ? event.data :
        event.data instanceof Blob ? await event.data.arrayBuffer() : null;
      if (!buffer || buffer.byteLength !== header.size ||
          sha256(new Uint8Array(buffer)) !== header.sha256) {
        throw new Error("chunk_hash_or_length_mismatch");
      }
      await current.handle.write(new Uint8Array(buffer), header.offset);
      current.offset += header.size;
      this._control("checkpoint", { id: current.manifest.id, offset: current.offset });
      this.onProgress({ direction: "receive", id: current.manifest.id,
        transferred: current.offset, total: current.manifest.size });
      return;
    }
    if (event.data.length > MAX_CONTROL_CHARS) throw new Error("control_too_large");
    const msg = JSON.parse(event.data);
    if (!msg || msg.v !== V2 || typeof msg.type !== "string") throw new Error("invalid_v2_control");
    if (msg.type === "begin") {
      if (this.receiving) throw new Error("overlapping_v2_files");
      const manifest = validateV2Manifest(msg);
      const handle = await this.store.open(manifest);
      const offset = handle.offset;
      if (!Number.isSafeInteger(offset) || offset < 0 || offset > manifest.size ||
          (offset !== manifest.size && offset % V2_CHUNK_BYTES !== 0)) {
        throw new Error("corrupt_authoritative_offset");
      }
      this.receiving = { manifest, handle, offset, header: null };
      this._control("resume", { id: manifest.id, offset });
      return;
    }
    if (msg.type === "resume") {
      const sender = this.sending;
      if (!sender || sender.manifest.id !== msg.id) throw new Error("unexpected_resume");
      sender.resume.resolve(msg.offset);
      return;
    }
    if (msg.type === "chunk") {
      const receiver = this.receiving;
      if (!receiver || receiver.header || msg.id !== receiver.manifest.id ||
          !Number.isSafeInteger(msg.offset) || msg.offset !== receiver.offset ||
          !Number.isSafeInteger(msg.size) || msg.size <= 0 ||
          msg.size > V2_CHUNK_BYTES ||
          msg.offset + msg.size > receiver.manifest.size ||
          !HEX64.test(msg.sha256)) {
        throw new Error("invalid_chunk_offset");
      }
      receiver.header = msg;
      return;
    }
    if (msg.type === "checkpoint") {
      const sender = this.sending;
      if (!sender || sender.manifest.id !== msg.id ||
          !Number.isSafeInteger(msg.offset) ||
          msg.offset < sender.acked || msg.offset > sender.sent ||
          (msg.offset !== sender.manifest.size && msg.offset % V2_CHUNK_BYTES !== 0)) {
        throw new Error("invalid_checkpoint_ack");
      }
      sender.acked = msg.offset;
      sender.changed?.resolve();
      sender.changed = null;
      this.onProgress({ direction: "send", stage: "committed", id: msg.id,
        transferred: msg.offset, total: sender.manifest.size });
      return;
    }
    if (msg.type === "end") {
      const receiver = this.receiving;
      if (!receiver || receiver.manifest.id !== msg.id ||
          receiver.header || receiver.offset !== receiver.manifest.size) {
        throw new Error("incomplete_v2_file");
      }
      this.receiving = null;
      const blob = await receiver.handle.finalize();
      await this.onFile({ ...receiver.manifest, blob, sha256: receiver.manifest.sha256 });
      this._control("complete", {
        id: msg.id, size: receiver.manifest.size, sha256: receiver.manifest.sha256
      });
      return;
    }
    if (msg.type === "complete") {
      const sender = this.sending;
      if (!sender || sender.manifest.id !== msg.id ||
          sender.manifest.size !== msg.size ||
          sender.manifest.sha256 !== msg.sha256 || sender.acked !== msg.size) {
        throw new Error("invalid_completion_ack");
      }
      sender.complete.resolve({ id: msg.id, size: msg.size, sha256: msg.sha256 });
      return;
    }
    if (msg.type === "cancel") {
      const receiver = this.receiving;
      if (receiver && receiver.manifest.id === msg.id) {
        await receiver.handle.discard();
        this.receiving = null;
        return;
      }
    }
    if (msg.type === "error") {
      if (this.sending?.manifest.id === msg.id) {
        this.sending.complete.reject(new Error("peer_rejected:" + String(msg.code).slice(0, 80)));
        this.sending.resume.reject(new Error("peer_rejected:" + String(msg.code).slice(0, 80)));
        return;
      }
    }
    throw new Error("unexpected_v2_message");
  }

  cancel() {
    if (this.sending && !this.closed) {
      this._control("cancel", { id: this.sending.manifest.id });
      this._failure(new Error("transfer_cancelled"));
    }
  }

  close() {
    if (this.closed) return;
    this._failure(new Error("session_closed"), true);
  }
}
