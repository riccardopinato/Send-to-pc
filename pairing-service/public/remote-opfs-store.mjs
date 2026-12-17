// Origin Private File System backing for RemoteFileProtocolV2.
// Staging: browser-only, authenticated RTC DataChannel, no HTTP byte relay.
// This does not claim that all browsers or crash patterns are physically tested.
import sha256 from "./vendor/sha256.min.mjs";
import { validateV2Manifest, V2_CHUNK_BYTES } from "./remote-file-v2.mjs";

const DIR = "send-to-pc-remote-partials-v2";
const HEADROOM = 16 * 1024 * 1024;
const MAX_META = 4096;
const MAX_PARTIALS = 8;
const STALE_MS = 24 * 60 * 60_000;

function safeId(id) {
  if (!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(id)) {
    throw new Error("invalid_transfer_id");
  }
  return id.toLowerCase();
}

export class RemoteOpfsStore {
  constructor({ directoryName = DIR } = {}) {
    // Don't permit an arbitrary path coming from QR/signaling.
    if (!/^[a-z0-9-]{8,70}$/.test(directoryName)) {
      throw new Error("invalid_opfs_namespace");
    }
    this.directoryName = directoryName;
  }

  async _root() {
    if (!globalThis.navigator?.storage?.getDirectory) {
      throw new Error("opfs_not_supported");
    }
    return (await navigator.storage.getDirectory())
      .getDirectoryHandle(this.directoryName, { create: true });
  }

  async _readMetadata(dir, id) {
    let handle;
    try {
      handle = await dir.getFileHandle(id + ".json", { create: false });
    } catch (error) {
      if (error.name === "NotFoundError") return null;
      throw error;
    }
    const file = await handle.getFile();
    if (file.size > MAX_META) throw new Error("corrupt_partial_metadata");
    return JSON.parse(await file.text());
  }

  async _persistMetadata(dir, id, metadata) {
    const handle = await dir.getFileHandle(id + ".json", { create: true });
    const text = JSON.stringify(metadata);
    if (text.length > MAX_META) throw new Error("metadata_limit");
    const writer = await handle.createWritable();
    await writer.write(text);
    await writer.close();
  }

  async _remove(dir, id) {
    for (const suffix of [".part", ".json"]) {
      try { await dir.removeEntry(id + suffix); }
      catch (error) { if (error.name !== "NotFoundError") throw error; }
    }
  }

  async open(input) {
    const manifest = validateV2Manifest({ v: 2, type: "begin", ...input });
    const id = safeId(manifest.id);
    const dir = await this._root();
    let meta = await this._readMetadata(dir, id);
    if (meta) {
      if (meta.id !== id || meta.name !== manifest.name ||
          meta.size !== manifest.size || meta.sha256 !== manifest.sha256 ||
          !Number.isSafeInteger(meta.offset) ||
          meta.offset < 0 || meta.offset > meta.size ||
          (meta.offset !== meta.size && meta.offset % V2_CHUNK_BYTES !== 0)) {
        throw new Error("resume_manifest_mismatch");
      }
    } else {
      let count = 0;
      for await (const [name] of dir.entries()) {
        if (name.endsWith(".json")) count++;
        if (count >= MAX_PARTIALS) throw new Error("partial_storage_limit");
      }
      const estimate = await navigator.storage.estimate?.();
      if (estimate && Number.isFinite(estimate.quota) && Number.isFinite(estimate.usage) &&
          estimate.quota - estimate.usage < manifest.size + HEADROOM) {
        throw new Error("insufficient_opfs_quota");
      }
      meta = {
        id, name: manifest.name, size: manifest.size,
        sha256: manifest.sha256, mime: manifest.mime,
        offset: 0, completed: false, updatedAt: Date.now()
      };
      // The partial file is initialized before its metadata so a failed
      // creation never leaves a false "received" journal state.
      await dir.getFileHandle(id + ".part", { create: true });
      await this._persistMetadata(dir, id, meta);
    }
    const store = this;
    const handle = await dir.getFileHandle(id + ".part", { create: false });
    const file = await handle.getFile();
    if (file.size < meta.offset) throw new Error("partial_shorter_than_journal");
    if (file.size > meta.offset) {
      // A crash between data commit and metadata commit leaves extra bytes;
      // discard only those unacknowledged bytes before resuming.
      const writable = await handle.createWritable({ keepExistingData: true });
      await writable.truncate(meta.offset);
      await writable.close();
    }

    return {
      get offset() { return meta.offset; },
      async write(bytes, offset) {
        if (meta.completed || offset !== meta.offset ||
            !(bytes instanceof Uint8Array) ||
            bytes.byteLength < 1 || bytes.byteLength > V2_CHUNK_BYTES ||
            offset + bytes.byteLength > meta.size) {
          throw new Error("opfs_offset_or_size_mismatch");
        }
        const stream = await handle.createWritable({ keepExistingData: true });
        await stream.seek(offset);
        await stream.write(bytes);
        await stream.close();
        // Metadata advances only AFTER the partial bytes are on disk.
        meta.offset += bytes.byteLength;
        meta.updatedAt = Date.now();
        await store._persistMetadata(dir, id, meta);
      },
      async finalize() {
        if (meta.offset !== meta.size) throw new Error("opfs_incomplete_transfer");
        const file = await handle.getFile();
        if (file.size !== meta.size) throw new Error("opfs_size_mismatch");
        const hash = sha256.create();
        const reader = file.stream().getReader();
        try {
          while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            hash.update(value);
          }
        } finally { reader.releaseLock(); }
        if (hash.hex() !== meta.sha256) {
          await Promise.allSettled([
            dir.removeEntry(id + ".part"), dir.removeEntry(id + ".json")
          ]);
          throw new Error("opfs_final_hash_mismatch");
        }
        meta.completed = true;
        meta.updatedAt = Date.now();
        await store._persistMetadata(dir, id, meta);
        // Blob snapshot is passed to the caller, which must explicitly request
        // download. Keep the durable file until user cleanup/expiry.
        return file;
      },
      async discard() { await Promise.allSettled([
        dir.removeEntry(id + ".part"), dir.removeEntry(id + ".json")
      ]); }
    };
  }

  async cleanupExpired(now = Date.now()) {
    const dir = await this._root();
    const removed = [];
    for await (const [name] of dir.entries()) {
      if (!name.endsWith(".json")) continue;
      const id = name.slice(0, -5);
      if (!/^[0-9a-f-]{36}$/i.test(id)) continue;
      let info;
      try { info = await this._readMetadata(dir, id); } catch { continue; }
      if (!info || !Number.isSafeInteger(info.updatedAt) ||
          info.updatedAt > now || now - info.updatedAt <= STALE_MS) continue;
      await this._remove(dir, id);
      removed.push(id);
    }
    return removed.length;
  }
}
