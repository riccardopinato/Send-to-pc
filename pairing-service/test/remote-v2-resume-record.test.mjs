import { test } from "node:test";
import assert from "node:assert/strict";
import { File } from "node:buffer";
import {
  REMOTE_V2_RESUME_KEY, REMOTE_V2_RESUME_TTL_MS,
  makeResumeRecord, readResumeRecord, writeResumeRecord, clearResumeRecord
} from "../public/remote-v2-resume-record.mjs";
const hash = "a".repeat(64);
const file = (name = "resume-proof.bin", size = 42, mime = "application/octet-stream") =>
  new File([new Uint8Array(size)], name, { type: mime });
const now = Date.now();

test("same SHA256, name, size and MIME retain upload ID across fresh QR", () => {
  const first = makeResumeRecord(file(), hash, null, now);
  const resumed = makeResumeRecord(file(), hash, first, now + 100);
  assert.equal(first.id, resumed.id);
  assert.equal(first.createdAt, resumed.createdAt);
});

test("modified byte content, name or MIME cannot inherit resumable identity", () => {
  const first = makeResumeRecord(file(), hash, null, now);
  assert.notEqual(makeResumeRecord(file(), "b".repeat(64), first, now).id, first.id);
  assert.notEqual(makeResumeRecord(file("other.bin"), hash, first, now).id, first.id);
  assert.notEqual(makeResumeRecord(file("resume-proof.bin", 50), hash, first, now).id, first.id);
  assert.notEqual(makeResumeRecord(file("resume-proof.bin", 42, "image/png"), hash, first, now).id, first.id);
});

test("expired or forged resume IDs are discarded", () => {
  const first = makeResumeRecord(file(), hash, null, now);
  assert.notEqual(makeResumeRecord(file(), hash, first,
    now + REMOTE_V2_RESUME_TTL_MS + 1).id, first.id);
  assert.notEqual(makeResumeRecord(file(), hash,
    { ...first, id: "../../etc/passwd" }, now).id, first.id);
});

test("disabled storage fails closed without leaking file bytes", () => {
  const data = new Map();
  const storage = {
    getItem: key => data.get(key) || null,
    setItem: (key, value) => data.set(key, value),
    removeItem: key => data.delete(key)
  };
  const entry = makeResumeRecord(file(), hash);
  assert.equal(writeResumeRecord(storage, entry), true);
  assert.equal(readResumeRecord(storage).id, entry.id);
  assert.deepEqual(Object.keys(readResumeRecord(storage)).sort(),
    ["createdAt", "id", "mime", "name", "sha256", "size", "v"].sort());
  assert.equal(JSON.stringify(entry).includes("pairingKey"), false);
  assert.equal(data.has(REMOTE_V2_RESUME_KEY), true);
  clearResumeRecord(storage);
  assert.equal(readResumeRecord(storage), null);
  const denied = {
    getItem: () => { throw new Error("disabled"); },
    setItem: () => { throw new Error("disabled"); },
    removeItem: () => { throw new Error("disabled"); }
  };
  assert.equal(readResumeRecord(denied), null);
  assert.equal(writeResumeRecord(denied, entry), false);
  clearResumeRecord(denied);
});

test("invalid size, SHA and non-Blob source are rejected before creating IDs", () => {
  assert.throws(() => makeResumeRecord(file(), "x"), /invalid_resume_source/);
  assert.throws(() => makeResumeRecord({}, hash), /invalid_resume_source/);
});
