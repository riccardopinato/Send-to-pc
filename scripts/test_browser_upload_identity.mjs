// Node built-in, no dependencies. Execute exact browser functions embedded in Kotlin.
// Run: node scripts/test_browser_upload_identity.mjs [path-to-LocalTransferServer.kt]
// --baseline demonstrates the pre-fix collision rather than claiming a passing regression.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { webcrypto } from 'node:crypto';
import { runInNewContext } from 'node:vm';
import { TextEncoder } from 'node:util';

const defaultPath = 'app/src/main/java/com/riccardopinato/inviaalpc/transfer/LocalTransferServer.kt';
const source = readFileSync(process.argv[2] ?? defaultPath, 'utf8');
const baseline = process.argv.includes('--baseline');
const CHUNK_SIZE = 4 * 1024 * 1024;
const HASH_CLIENT_LIMIT = 32 * 1024 * 1024;
const labels = {
  paused: 'paused', resume: 'resume', pause: 'pause', reconnecting: 'reconnecting',
  resumedFrom: 'resumed', integrity: 'verified', hashSkipped: 'skipped', selectionOnly: 'selection-only'
};
function between(begin, end) {
  const b = source.indexOf(begin);
  const e = source.indexOf(end, b + begin.length);
  assert(b >= 0 && e > b, 'cannot find production browser function: ' + begin);
  return source.slice(b, e);
}
const code = [
  source.split('\n').find(line => line.startsWith('const selectionUploadIds=')) ?? '',
  between('async function stableUploadId(', 'async function fetchUploadStatus('),
  between('async function uploadResumable(', 'async function uploadFiles('),
  'this.api={stableUploadId,clientSha256,uploadResumable};'
].join('\n');
const safeRandom = {getRandomValues: webcrypto.getRandomValues.bind(webcrypto)};
function fixture(content, size = content.length, name = 'same.bin') {
  const bytes = new TextEncoder().encode(content);
  return Object.freeze({
    name, size, lastModified: 1700000000000, type: 'application/octet-stream',
    marker: content,
    // Large-file fixtures are symbolic: they must never read/hash full data.
    async arrayBuffer() {
      assert(size <= HASH_CLIENT_LIMIT, 'large file should not be read for hashing');
      return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
    }
  });
}
function makeBrowser(crypto, records = new Map(), opts = {}) {
  const probes = [], chunks = [], cancels = [];
  let ackLost = false;
  const sandbox = {
    CHUNK_SIZE, HASH_CLIENT_LIMIT, TextEncoder, Uint8Array, WeakMap,
    window: {crypto}, crypto, AbortController, setTimeout, clearTimeout,
    I: labels, humanBytes: String, fmt: (label, amount) => label + amount,
    waitWhilePaused: async () => {},
    cancelRemote: async (id) => {
      cancels.push(id);
      // Model existing server semantics: cancellation is best effort, and a
      // completed receipt is not removable. This is not a MediaStore test.
      if (opts.onCancel) await opts.onCancel(id, records);
    },
    fetchUploadStatus: async (id, total, signal) => {
      probes.push(id);
      if (opts.onProbe) await opts.onProbe(id, signal);
      const r = records.get(id);
      return {id, total, received: r?.received ?? 0, completed: r?.received === total, sha256: r?.sha256 ?? null};
    },
    uploadChunk: async (file, state, row, expectedHash) => {
      chunks.push({id: state.uploadId, offset: state.offset, marker: file.marker, expectedHash});
      let r = records.get(state.uploadId);
      if (!r) {
        r = {received: 0, segments: []};
        records.set(state.uploadId, r);
      }
      assert.equal(state.offset, r.received, 'must use receiver offset');
      const end = Math.min(file.size, state.offset + CHUNK_SIZE);
      r.segments.push(file.marker);
      r.received = end;
      if (end === file.size) r.sha256 = opts.wrongHash ? '0'.repeat(64) : expectedHash;
      if (opts.loseFirstAck && !ackLost) {
        ackLost = true;
        throw new Error('network');
      }
      return {id: state.uploadId, total: file.size, received: end, completed: end === file.size, sha256:r.sha256 ?? null};
    },
  };
  runInNewContext(code, sandbox);
  return {...sandbox.api, records, probes, chunks, cancels};
}
function row() {
  return {pause:{},cancel:{},meta:{textContent:''},hash:{textContent:''}};
}
const a = fixture('AAAA'), b = fixture('BBBB'), copy = fixture('AAAA');
const largeA = fixture('old-bytes', HASH_CLIENT_LIMIT + CHUNK_SIZE);
const largeB = fixture('new-bytes', largeA.size);
const unverified = makeBrowser(safeRandom);
const ua = await unverified.stableUploadId(largeA, null);
const ub = await unverified.stableUploadId(largeB, null);
if (baseline) {
  assert.equal(ua, ub, 'baseline must reproduce metadata collision');
  unverified.records.set(ua, {received: largeA.size, segments:[largeA.marker]});
  const result = await unverified.uploadResumable(largeB, row());
  assert.equal(result.alreadyCompleted, true);
  assert.equal(unverified.chunks.length, 0);
  assert.deepEqual(unverified.records.get(ua).segments,[largeA.marker]);
  const partial = makeBrowser(safeRandom);
  const id = await partial.stableUploadId(largeA, null);
  partial.records.set(id,{received:CHUNK_SIZE,segments:[largeA.marker]});
  await partial.uploadResumable(largeB,row());
  assert.equal(partial.chunks[0].offset,CHUNK_SIZE);
  assert(partial.records.get(id).segments.includes(largeB.marker));
  console.log('BASELINE REPRODUCED: false completed; mixed old/new prefix-tail');
  process.exit(0);
}

let checks=0;
function ck(condition,label){assert(condition,label); checks++;}
const verified = makeBrowser(webcrypto);
const ha=await verified.clientSha256(a), hb=await verified.clientSha256(b);
ck(ha!==hb && /^[0-9a-f]{64}$/.test(ha),'actual full SHA differs for same metadata');
const sa=await verified.stableUploadId(a,ha), sb=await verified.stableUploadId(b,hb);
ck(sa!==sb,'same metadata different bytes have distinct verified IDs');
ck(sa===await verified.stableUploadId(copy,await verified.clientSha256(copy)),'identical content and metadata resume');
ck(sa!==await verified.stableUploadId(fixture('AAAA',4,'renamed.bin'),ha),'different filename is not silently conflated');
ck(/^v2_sha256_[0-9a-f]{64}$/.test(sa),'verified ID new namespace and accepted server regex');
ck(await verified.clientSha256(largeA)===null,'large file has no whole-file client hash');
ck(await unverified.clientSha256(a)===null,'unavailable subtle crypto yields no hash');
ck(ua!==ub,'same metadata different File objects have distinct selection IDs');
ck(ua===await unverified.stableUploadId(largeA,null),'same selected immutable File can resume');
ck(ua!==await unverified.stableUploadId(fixture('old-bytes',largeA.size),null),'reselection is new upload even if bytes match');
ck(ua!==await makeBrowser(safeRandom).stableUploadId(largeA,null),'new page has no previous selection identity');
ck(/^v2_selection_[0-9a-f]{48}$/.test(ua),'selection ID uses 192-bit crypto random and fits protocol');
await assert.rejects(makeBrowser(undefined).uploadResumable(a,row()), /upload_identity_unavailable/);checks++;
await assert.rejects(makeBrowser({getRandomValues(){throw Error('unavailable')}}).uploadResumable(a,row()), /upload_identity_unavailable/);checks++;
const failClosed=makeBrowser(undefined);
await assert.rejects(failClosed.uploadResumable(a,row()), /upload_identity_unavailable/);
ck(failClosed.probes.length===0 && failClosed.chunks.length===0,'no secure ID, no status/write');
unverified.records.set(ua,{received:largeA.size,segments:[largeA.marker]});
const secondRow=row();
const second=await unverified.uploadResumable(largeB,secondRow);
ck(second.alreadyCompleted===false,'previous identical metadata completed upload not reused');
ck(unverified.chunks[0].offset===0 && unverified.chunks[0].id===ub,'new selection starts zero');
ck(unverified.records.get(ua).segments.every(x=>x===largeA.marker),'past committed file unchanged');
ck(unverified.records.get(ub).segments.every(x=>x===largeB.marker),'new file contains only selected bytes');
ck(secondRow.resumeAcrossSelection===false,'UI marks no cross-reselection resume');
const partial=makeBrowser(safeRandom);
const pa=await partial.stableUploadId(largeA,null);
partial.records.set(pa,{received:CHUNK_SIZE,segments:[largeA.marker]});
await partial.uploadResumable(largeB,row());
ck(partial.chunks[0].offset===0 && partial.chunks[0].id!==pa,'old partial prefix never reattached to new File');
ck(partial.records.get(pa).received===CHUNK_SIZE,'old partial untouched, normal expiry retained');
const retry=makeBrowser(safeRandom,new Map(),{loseFirstAck:true});
await retry.uploadResumable(largeA,row());
ck(retry.probes.length===2 && retry.probes[0]===retry.probes[1],'lost ACK status probe retains same selection ID');
ck(retry.chunks[0].offset===0 && retry.chunks[1].offset===CHUNK_SIZE,'confirmed receiver offset after loss, no replay');
ck(retry.chunks.every(c=>c.id===retry.probes[0] && c.expectedHash===null),'in-flight retries preserve exact random ID without invented hash');
const vtransfer=makeBrowser(webcrypto);
const verifiedRow=row();
await vtransfer.uploadResumable(a,verifiedRow);
ck(vtransfer.chunks[0].expectedHash===ha && verifiedRow.resumeAcrossSelection===true,'known client hash and UI semantics preserved');
const vresult=await vtransfer.uploadResumable(copy,row());
ck(vresult.alreadyCompleted===true && vtransfer.chunks.length===1,'known exact content receipt may be reused');
await assert.rejects(makeBrowser(webcrypto,new Map(),{wrongHash:true}).uploadResumable(a,row()),/hash_mismatch/);checks++;
ck(source.includes("row.resumeAcrossSelection?I.notTransferred:I.notTransferredRestart"),'failure copy distinguishes selection-only');
ck(source.includes("e.message==='upload_identity_unavailable'?I.identityUnavailable"),'identity failure is surfaced');
// Cancelling during the very first authenticated status probe must still
// attempt cleanup by exact secure ID. At this point no local offset/POST exists.
for (const initial of ['partial','missing','completed']) {
  let probeStarted, releaseCancel;
  const started = new Promise(resolve => { probeStarted = resolve; });
  const heldCancel = new Promise(resolve => { releaseCancel = resolve; });
  const receiver = makeBrowser(webcrypto, new Map(), {
    onProbe: (id, signal) => new Promise((resolve,reject) => {
      signal.addEventListener('abort', () => reject(new DOMException('Aborted','AbortError')), {once:true});
      probeStarted(id);
    }),
    onCancel: async (id, records) => {
      await heldCancel;
      if (initial === 'partial') records.delete(id);
    }
  });
  const id = await receiver.stableUploadId(a, ha);
  if (initial !== 'missing') receiver.records.set(id, {
    received: initial === 'completed' ? a.size : 2,
    segments: [a.marker], sha256: initial === 'completed' ? ha : null
  });
  const cancelledRow = row();
  let settled = false;
  const upload = receiver.uploadResumable(a,cancelledRow);
  const observed = assert.rejects(upload,/cancelled/).then(() => { settled = true; });
  ck(await started===id,'cancel scenario reaches exact initial receiver probe: '+initial);
  cancelledRow.cancel.onclick();
  cancelledRow.cancel.onclick();
  // Let the abort settle and enter the production finally block.
  await new Promise(resolve=>setImmediate(resolve));
  ck(receiver.cancels.length===1 && receiver.cancels[0]===id,'one exact cancel attempt before first receipt: '+initial);
  ck(receiver.chunks.length===0,'no upload POST after first-probe cancel: '+initial);
  ck(!settled,'batch completion waits for bounded remote cancellation: '+initial);
  releaseCancel();
  await observed;
  ck(initial==='completed' ? receiver.records.has(id) : !receiver.records.has(id),
    'receiver model preserves completed record or removes only partial: '+initial);
}
console.log('PASS browser identity checks: '+checks);
