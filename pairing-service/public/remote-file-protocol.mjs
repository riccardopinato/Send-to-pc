// File framing for an ordered, reliable, encrypted RTCDataChannel.
// Staging ceiling is deliberately small until streaming-to-disk and
// resumption are independently verified. Not an HTTP or TURN transport.
export const PROTOCOL_VERSION = 1;
export const MAX_STAGING_FILE_BYTES = 16 * 1024 * 1024;
export const MAX_CHUNK_BYTES = 16 * 1024;
const MAX_BUFFER_BYTES = 256 * 1024;
const LOW_BUFFER_BYTES = 64 * 1024;
const MAX_CONTROL_CHARS = 2048;

function sanitizeName(name) {
  if (typeof name !== "string") return null;
  const leaf = name.replaceAll("\\", "/").split("/").pop()
    .replace(/[\u0000-\u001f\u007f]/g, "_").trim();
  return leaf && leaf !== "." && leaf !== ".." ? leaf.slice(0, 120) : null;
}

function isId(id) {
  return typeof id === "string" && /^[0-9a-f-]{36}$/i.test(id);
}

export async function sha256Hex(buffer) {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", buffer));
  return [...digest].map(b => b.toString(16).padStart(2, "0")).join("");
}

export class RemoteFileProtocol {
  constructor(channel, { onFile = () => {}, onError = () => {}, onProgress = () => {} } = {}) {
    if (!channel || typeof channel.send !== "function") {
      throw new TypeError("RTCDataChannel required");
    }
    channel.binaryType = "arraybuffer";
    this.channel = channel;
    this.onFile = onFile;
    this.onError = onError;
    this.onProgress = onProgress;
    this.receiving = null;
    this.sending = null;
    this.disposed = false;
    this.onMessageBound = evt => { this._handleMessage(evt).catch(error => this._fail(error)); };
    // Idle close after a verified ACK is normal session teardown.
    // In-flight transfers must still fail closed and reject pending ACKs.
    this.onCloseBound = () => {
      if (this.sending || this.receiving) this._fail(new Error("datachannel_closed"));
    };
    channel.addEventListener("message", this.onMessageBound);
    channel.addEventListener("close", this.onCloseBound);
  }

  _sendControl(type, data) {
    if (this.channel.readyState !== "open") throw new Error("datachannel_not_open");
    this.channel.send(JSON.stringify({ v: PROTOCOL_VERSION, type, ...data }));
  }

  _fail(error) {
    const failure = error instanceof Error ? error : new Error(String(error));
    if (this.sending) {
      this.sending.reject(failure);
      this.sending = null;
    }
    if (this.receiving && this.channel.readyState === "open") {
      try { this._sendControl("error", { id: this.receiving.id, code: failure.message.slice(0, 80) }); }
      catch { /* disconnect */ }
    }
    this.receiving = null;
    this.onError(failure);
  }

  async _waitForBuffer() {
    if (this.channel.bufferedAmount <= MAX_BUFFER_BYTES) return;
    this.channel.bufferedAmountLowThreshold = LOW_BUFFER_BYTES;
    await new Promise((resolve, reject) => {
      const cleanup = () => {
        clearTimeout(timeout);
        this.channel.removeEventListener("bufferedamountlow", drained);
        this.channel.removeEventListener("close", closed);
      };
      const drained = () => { cleanup(); resolve(); };
      const closed = () => { cleanup(); reject(new Error("datachannel_closed")); };
      const timeout = setTimeout(() => { cleanup(); reject(new Error("backpressure_timeout")); }, 20000);
      this.channel.addEventListener("bufferedamountlow", drained);
      this.channel.addEventListener("close", closed);
      if (this.channel.bufferedAmount <= LOW_BUFFER_BYTES) drained();
    });
  }

  async sendFile(file) {
    if (this.disposed || this.channel.readyState !== "open") {
      throw new Error("datachannel_not_open");
    }
    if (this.sending) throw new Error("send_already_in_progress");
    if (!(file instanceof Blob) || file.size < 0 || file.size > MAX_STAGING_FILE_BYTES) {
      throw new Error("staging_file_limit");
    }
    const name = sanitizeName(file.name || "file.bin");
    if (!name) throw new Error("invalid_file_name");
    const bytes = await file.arrayBuffer();
    const hash = await sha256Hex(bytes);
    const id = crypto.randomUUID();
    let resolveAck, rejectAck;
    const acknowledged = new Promise((resolve, reject) => {
      resolveAck = resolve; rejectAck = reject;
    });
    this.sending = { id, size: file.size, sha256: hash, resolve: resolveAck, reject: rejectAck };
    try {
      this._sendControl("begin", {
        id, name, size: file.size, sha256: hash,
        mime: /^[\x20-\x7e]{0,100}$/.test(file.type) ? file.type : ""
      });
      const data = new Uint8Array(bytes);
      for (let offset = 0; offset < data.byteLength; offset += MAX_CHUNK_BYTES) {
        await this._waitForBuffer();
        if (this.channel.readyState !== "open") throw new Error("datachannel_closed");
        this.channel.send(data.slice(offset, offset + MAX_CHUNK_BYTES).buffer);
        this.onProgress({ direction: "send", id, transferred: Math.min(offset + MAX_CHUNK_BYTES, data.byteLength), total: file.size });
      }
      await this._waitForBuffer();
      this._sendControl("end", { id });
      let timeout;
      try {
        return await Promise.race([
          acknowledged,
          new Promise((_, reject) => {
            timeout = setTimeout(() => reject(new Error("ack_timeout")), 20000);
          })
        ]);
      } finally {
        clearTimeout(timeout);
      }
    } finally {
      if (this.sending?.id === id) this.sending = null;
    }
  }

  async _handleMessage(event) {
    if (this.disposed) return;
    if (typeof event.data !== "string") {
      if (!this.receiving) throw new Error("unexpected_binary_frame");
      const payload = event.data instanceof ArrayBuffer ? event.data :
        (event.data instanceof Blob ? await event.data.arrayBuffer() : null);
      if (!payload || payload.byteLength < 1 || payload.byteLength > MAX_CHUNK_BYTES) {
        throw new Error("invalid_chunk_size");
      }
      const state = this.receiving;
      if (state.received + payload.byteLength > state.size) throw new Error("file_size_exceeded");
      state.parts.push(payload);
      state.received += payload.byteLength;
      this.onProgress({ direction: "receive", id: state.id, transferred: state.received, total: state.size });
      return;
    }
    if (event.data.length > MAX_CONTROL_CHARS) throw new Error("control_too_large");
    const message = JSON.parse(event.data);
    if (!message || message.v !== PROTOCOL_VERSION || typeof message.type !== "string") {
      throw new Error("invalid_control");
    }

    if (message.type === "begin") {
      const name = sanitizeName(message.name);
      if (this.receiving || !isId(message.id) || !name ||
          !Number.isSafeInteger(message.size) || message.size < 0 ||
          message.size > MAX_STAGING_FILE_BYTES ||
          !/^[0-9a-f]{64}$/.test(message.sha256) ||
          typeof message.mime !== "string" || message.mime.length > 100) {
        throw new Error("invalid_file_manifest");
      }
      this.receiving = {
        id: message.id, name, size: message.size,
        sha256: message.sha256, mime: message.mime,
        parts: [], received: 0
      };
      return;
    }

    if (message.type === "end") {
      const state = this.receiving;
      if (!state || state.id !== message.id || state.received !== state.size) {
        throw new Error("incomplete_file");
      }
      // Clear active receiver before computing digest to reject overlapping transfers.
      this.receiving = null;
      const blob = new Blob(state.parts, { type: state.mime || "application/octet-stream" });
      const digest = await sha256Hex(await blob.arrayBuffer());
      if (digest !== state.sha256) {
        this._sendControl("error", { id: state.id, code: "hash_mismatch" });
        throw new Error("hash_mismatch");
      }
      try {
        await this.onFile({ id: state.id, name: state.name, blob, sha256: digest });
      } catch (error) {
        this._sendControl("error", { id: state.id, code: "receiver_rejected" });
        throw error;
      }
      this._sendControl("ack", { id: state.id, size: state.size, sha256: digest });
      return;
    }

    if (message.type === "ack") {
      const current = this.sending;
      if (!current || current.id !== message.id ||
          current.size !== message.size || current.sha256 !== message.sha256) {
        throw new Error("invalid_file_ack");
      }
      current.resolve({ id: current.id, size: current.size, sha256: current.sha256 });
      return;
    }
    if (message.type === "error") {
      if (this.sending && message.id === this.sending.id) {
        this.sending.reject(new Error("peer_rejected:" + String(message.code || "unknown")));
        this.sending = null;
      }
      return;
    }
    throw new Error("unknown_frame");
  }

  close() {
    if (this.disposed) return;
    this.disposed = true;
    this.channel.removeEventListener("message", this.onMessageBound);
    this.channel.removeEventListener("close", this.onCloseBound);
    if (this.sending || this.receiving) this._fail(new Error("session_closed"));
  }
}
