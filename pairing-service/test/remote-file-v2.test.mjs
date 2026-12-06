import { test } from "node:test";
import assert from "node:assert/strict";
import { File } from "node:buffer";
import {
  RemoteFileProtocolV2, V2, V2_CHUNK_BYTES, V2_MAX_FILE_BYTES,
  hashBlobStreaming, validateV2Manifest
} from "../public/remote-file-v2.mjs";

class FakeChannel extends EventTarget {
  readyState = "open";
  bufferedAmount = 0;
  bufferedAmountLowThreshold = 0;
  peer = null;
  transform = null;
  send(data) {
    if (this.readyState !== "open") throw new Error("channel_closed");
    const delivered = this.transform ? this.transform(data) : data;
    queueMicrotask(() => {
      if (this.peer?.readyState === "open") {
        this.peer.dispatchEvent(new MessageEvent("message", { data: delivered }));
      }
    });
  }
  close() {
    if (this.readyState === "closed") return;
    this.readyState = "closed";
    this.dispatchEvent(new Event("close"));
    if (this.peer?.readyState !== "closed") this.peer.close();
  }
}
function pair() {
  const a = new FakeChannel(), b = new FakeChannel();
  a.peer = b; b.peer = a;
  return [a, b];
}
class MemoryStore {
  data = new Map();
  opens = [];
  async open(manifest) {
    let record = this.data.get(manifest.id);
    if (!record) {
      record = { manifest, offset: 0, bytes: new Uint8Array(manifest.size), completed: false };
      this.data.set(manifest.id, record);
    } else if (record.manifest.sha256 !== manifest.sha256 ||
               record.manifest.size !== manifest.size ||
               record.manifest.name !== manifest.name) {
      throw new Error("resume_manifest_mismatch");
    }
    this.opens.push(record.offset);
    const store = this;
    return {
      get offset() { return record.offset; },
      async write(bytes, offset) {
        if (offset !== record.offset || offset + bytes.length > record.manifest.size) {
          throw new Error("invalid_disk_offset");
        }
        record.bytes.set(bytes, offset);
        record.offset += bytes.length;
      },
      async finalize() {
        if (record.offset !== record.manifest.size) throw new Error("incomplete");
        const verified = await hashBlobStreaming(new Blob([record.bytes]));
        if (verified !== record.manifest.sha256) throw new Error("hash_mismatch");
        record.completed = true;
        return new Blob([record.bytes]);
      },
      async discard() { store.data.delete(manifest.id); }
    };
  }
}

function makeFile(size = 131321) {
  const bytes = new Uint8Array(size).map((_, i) => (i * 43 + 17) & 255);
  return new File([bytes], "v2-proof.bin", { type: "application/octet-stream" });
}

test("v2 actual streaming beyond 16 MiB, integrity and end-to-end checkpoint ACK", async () => {
  const [a, b] = pair();
  const store = new MemoryStore();
  let incoming;
  const left = new RemoteFileProtocolV2(a, { store: new MemoryStore() });
  const right = new RemoteFileProtocolV2(b, {
    store, onFile: item => { incoming = item; }
  });
  const file = makeFile(17 * 1024 * 1024 + 39);
  const ack = await left.sendFile(file);
  assert.equal(ack.size, file.size);
  assert.equal(ack.sha256, await hashBlobStreaming(file));
  assert.deepEqual(new Uint8Array(await incoming.blob.arrayBuffer()),
    new Uint8Array(await file.arrayBuffer()));
  assert.deepEqual(store.opens, [0]);
  left.close(); right.close();
});

test("v2 reconnect resumes from persisted verified offset, without retransmitting zero", async () => {
  const file = makeFile(750000);
  const id = crypto.randomUUID();
  const store = new MemoryStore();
  const [a, b] = pair();
  let interrupted = false;
  const left = new RemoteFileProtocolV2(a, { store: new MemoryStore(), onError: () => {} });
  const right = new RemoteFileProtocolV2(b, {
    store,
    onProgress: info => {
      if (!interrupted && info.direction === "receive" &&
          info.transferred >= V2_CHUNK_BYTES * 4) {
        interrupted = true;
        a.close();
      }
    },
    onError: () => {}
  });
  await assert.rejects(() => left.sendFile(file, { id }), /channel_closed|datachannel_closed/);
  assert.equal(interrupted, true);
  assert.ok(store.data.get(id).offset > 0);
  const firstOffset = store.data.get(id).offset;
  left.close(); right.close();

  const [c, d] = pair();
  let received;
  const sender = new RemoteFileProtocolV2(c, { store: new MemoryStore() });
  const recipient = new RemoteFileProtocolV2(d, {
    store, onFile: item => { received = item; }
  });
  const ack = await sender.sendFile(file, { id });
  assert.equal(ack.size, file.size);
  assert.equal(store.opens[1], firstOffset);
  assert.deepEqual(new Uint8Array(await received.blob.arrayBuffer()),
    new Uint8Array(await file.arrayBuffer()));
  sender.close(); recipient.close();
});

test("v2 refuses chunk substitution and never marks corrupted file completed", async () => {
  const [a, b] = pair(), store = new MemoryStore();
  let corrupted = false;
  a.transform = payload => {
    if (corrupted || typeof payload === "string") return payload;
    corrupted = true;
    const modified = payload.slice(0);
    new Uint8Array(modified)[0] ^= 0x7f;
    return modified;
  };
  const sender = new RemoteFileProtocolV2(a, { store: new MemoryStore(), onError: () => {} });
  const receiver = new RemoteFileProtocolV2(b, { store, onError: () => {} });
  await assert.rejects(() => sender.sendFile(makeFile()), /channel_closed|datachannel_closed/);
  assert.equal(corrupted, true);
  assert.equal([...store.data.values()][0].completed, false);
  sender.close(); receiver.close();
});

test("v2 enforces safe 64-bit bounds, manifest identity and chunk size", async () => {
  const basic = {
    v: V2, type: "begin", id: crypto.randomUUID(), name: "../safe.txt",
    size: 12, sha256: "f".repeat(64), mime: "text/plain", chunkSize: V2_CHUNK_BYTES
  };
  assert.equal(validateV2Manifest(basic).name, "safe.txt");
  assert.throws(() => validateV2Manifest({ ...basic, size: Number.MAX_SAFE_INTEGER }),
    /invalid_v2_manifest/);
  assert.throws(() => validateV2Manifest({ ...basic, size: V2_MAX_FILE_BYTES + 1 }),
    /invalid_v2_manifest/);
  assert.throws(() => validateV2Manifest({ ...basic, sha256: "a" }),
    /invalid_v2_manifest/);
  assert.throws(() => validateV2Manifest({ ...basic, chunkSize: 65536 }),
    /invalid_v2_manifest/);
  assert.throws(() => validateV2Manifest({ ...basic, id: "../../etc/passwd" }),
    /invalid_v2_manifest/);
  assert.throws(() => validateV2Manifest({ ...basic, size: 0 }),
    /invalid_v2_manifest/);
});

test("v2 explicit pause/resume does not lose byte integrity", async () => {
  const [a, b] = pair();
  const sender = new RemoteFileProtocolV2(a, { store: new MemoryStore() });
  const receiver = new RemoteFileProtocolV2(b, { store: new MemoryStore() });
  sender.pause();
  const pending = sender.sendFile(makeFile(100000));
  await new Promise(resolve => setTimeout(resolve, 25));
  assert.equal(sender.paused, true);
  sender.resume();
  const ack = await pending;
  assert.equal(ack.size, 100000);
  sender.close(); receiver.close();
});

test("v2 clean DataChannel close after final ACK is not reported as an error", async () => {
  const [a, b] = pair();
  const errors = [];
  const left = new RemoteFileProtocolV2(a, {
    store: new MemoryStore(), onError: e => errors.push(e.message)
  });
  const right = new RemoteFileProtocolV2(b, {
    store: new MemoryStore(), onError: e => errors.push(e.message)
  });
  const ack = await left.sendFile(makeFile(100008));
  assert.equal(ack.size, 100008);
  b.close();
  left.close(); right.close();
  assert.deepEqual(errors, [], "verified idle close must not be a transfer failure");
});

test("v2 closing a DataChannel while a file is pending rejects it", async () => {
  const [a, b] = pair();
  const errors = [];
  const left = new RemoteFileProtocolV2(a, {
    store: new MemoryStore(), onError: e => errors.push(e.message)
  });
  const right = new RemoteFileProtocolV2(b, {
    store: new MemoryStore(), onError: e => errors.push(e.message)
  });
  left.pause();
  const pending = left.sendFile(makeFile(180000));
  for (let attempt = 0; attempt < 30 && !left.sending; attempt++) {
    await new Promise(resolve => setTimeout(resolve, 5));
  }
  assert.ok(left.sending, "send should be in flight");
  b.close();
  await assert.rejects(pending, /datachannel_closed|channel_closed/);
  assert.ok(errors.includes("datachannel_closed"));
  left.close(); right.close();
});

test("v2 synthetic 4-GiB offset uses 64-bit-safe resume math without allocating a large Blob", async () => {
  // Arithmetic-only fixture. The real Android and OPFS journal suites check
  // final SHA-256 separately. No claim is made of a physical 4-GiB transfer.
  const resumedAt = 2 ** 32;
  const total = resumedAt + V2_CHUNK_BYTES;
  const tail = new Uint8Array(V2_CHUNK_BYTES).map((_, i) => (i * 13 + 19) & 255);
  const sparse = new File([], "sparse-offset.bin", { type: "application/octet-stream" });
  Object.defineProperty(sparse, "size", { value: total });
  Object.defineProperty(sparse, "slice", {
    value: (start, end) => {
      assert.equal(start, resumedAt);
      assert.equal(end, total);
      return new Blob([tail]);
    }
  });
  const receiverStore = {
    async open(manifest) {
      assert.equal(manifest.size, total);
      let offset = resumedAt;
      return {
        get offset() { return offset; },
        async write(bytes, start) {
          assert.equal(start, resumedAt);
          assert.deepEqual(bytes, tail);
          offset += bytes.length;
        },
        async finalize() {
          assert.equal(offset, total);
          return new Blob([tail]); // Synthetic test, not an integrity oracle.
        }
      };
    }
  };
  const [a, b] = pair();
  const sender = new RemoteFileProtocolV2(a, { store: new MemoryStore() });
  const receiver = new RemoteFileProtocolV2(b, { store: receiverStore });
  const ack = await sender.sendFile(sparse, { sha256: "0".repeat(64) });
  assert.equal(ack.size, total);
  sender.close(); receiver.close();
});
