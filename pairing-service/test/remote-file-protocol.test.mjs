import { test } from "node:test";
import assert from "node:assert/strict";
import { File } from "node:buffer";
import { RemoteFileProtocol, MAX_CHUNK_BYTES, MAX_STAGING_FILE_BYTES, sha256Hex } from "../public/remote-file-protocol.mjs";

class FakeChannel extends EventTarget {
  readyState = "open";
  bufferedAmount = 0;
  bufferedAmountLowThreshold = 0;
  peer = null;
  sentBinary = 0;
  tamper = null;
  send(data) {
    if (this.readyState !== "open") throw new Error("closed");
    if (typeof data !== "string") {
      this.sentBinary++;
      if (data.byteLength > MAX_CHUNK_BYTES) throw new Error("oversized chunk");
    }
    const delivered = this.tamper ? this.tamper(data) : data;
    queueMicrotask(() => {
      if (this.peer?.readyState === "open") {
        this.peer.dispatchEvent(new MessageEvent("message", { data: delivered }));
      }
    });
  }
  close() {
    this.readyState = "closed";
    this.dispatchEvent(new Event("close"));
  }
}
function makePair() {
  const a = new FakeChannel(), b = new FakeChannel();
  a.peer = b; b.peer = a;
  return [a, b];
}

test("binary chunks, SHA-256 and exact ACK over reliable channel", async () => {
  const [a, b] = makePair();
  let received = null;
  const left = new RemoteFileProtocol(a);
  const right = new RemoteFileProtocol(b, {
    onFile: file => { received = file; }
  });
  const source = new Uint8Array(320 * 1024);
  for (let i = 0; i < source.length; i++) source[i] = (i * 43 + 17) & 255;
  const file = new File([source], "a.bin", { type: "application/octet-stream" });
  const ack = await left.sendFile(file);
  assert.equal(ack.size, source.length);
  assert.equal(ack.sha256, await sha256Hex(source.buffer));
  assert.equal(received?.name, "a.bin");
  assert.deepEqual(new Uint8Array(await received.blob.arrayBuffer()), source);
  assert.ok(a.sentBinary >= 20);
  left.close(); right.close();
});

test("rejects oversized staged files before sending metadata", async () => {
  const [a] = makePair();
  const client = new RemoteFileProtocol(a);
  await assert.rejects(
    () => client.sendFile(new File([new Uint8Array(MAX_STAGING_FILE_BYTES + 1)], "big.bin")),
    /staging_file_limit/
  );
  assert.equal(a.sentBinary, 0);
  client.close();
});

test("rejects invalid manifest and never exposes a corrupt blob", async () => {
  const [a, b] = makePair();
  const errors = [];
  let written = 0;
  const receiver = new RemoteFileProtocol(b, {
    onFile: () => { written++; },
    onError: error => errors.push(error.message)
  });
  const fake = {
    v: 1, type: "begin", id: crypto.randomUUID(),
    name: "../../../foo.bin", size: MAX_STAGING_FILE_BYTES + 1,
    sha256: "0".repeat(64), mime: ""
  };
  a.send(JSON.stringify(fake));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(written, 0);
  assert.ok(errors.includes("invalid_file_manifest"));
  receiver.close();
});

test("detects binary tampering and denies positive receiver ACK", async () => {
  const [a, b] = makePair();
  let saved = 0;
  const errors = [];
  const sender = new RemoteFileProtocol(a);
  const receiver = new RemoteFileProtocol(b, {
    onFile: () => { saved++; },
    onError: error => errors.push(error.message)
  });
  a.tamper = data => {
    if (typeof data === "string") return data;
    const modified = data.slice(0);
    new Uint8Array(modified)[0] ^= 0x7f;
    a.tamper = null;
    return modified;
  };
  await assert.rejects(
    () => sender.sendFile(new File([new Uint8Array(32768).fill(9)], "tamper.bin")),
    /peer_rejected:hash_mismatch/
  );
  assert.equal(saved, 0);
  assert.ok(errors.includes("hash_mismatch"));
  sender.close(); receiver.close();
});

test("idle channel closure after ACK is not reported as a transfer failure", async () => {
  const [a, b] = makePair();
  const errors = [];
  const left = new RemoteFileProtocol(a, { onError: e => errors.push(e.message) });
  const right = new RemoteFileProtocol(b, {
    onFile: () => {},
    onError: e => errors.push(e.message)
  });
  const ack = await left.sendFile(new File([new Uint8Array(128).fill(3)], "done.bin"));
  assert.equal(ack.size, 128);
  a.close();
  b.close();
  left.close();
  right.close();
  assert.deepEqual(errors, []);
});

test("channel closure before ACK rejects in-flight transfer", async () => {
  const [a] = makePair();
  const errors = [];
  const left = new RemoteFileProtocol(a, { onError: e => errors.push(e.message) });
  const pending = left.sendFile(new File([new Uint8Array(192).fill(7)], "pending.bin"));
  // SHA-256 is asynchronous: wait until the manifest has entered the ACK
  // wait, otherwise the synthetic close races ahead of transfer startup.
  for (let attempt = 0; attempt < 30 && !left.sending; attempt++) {
    await new Promise(resolve => setTimeout(resolve, 5));
  }
  assert.ok(left.sending, "expected an in-flight transfer");
  a.close();
  await assert.rejects(pending, /datachannel_closed/);
  assert.deepEqual(errors, ["datachannel_closed"]);
  left.close();
});
