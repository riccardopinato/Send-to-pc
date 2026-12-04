import { test } from "node:test";
import assert from "node:assert/strict";
import {
  createRemoteQrPairing, parseRemoteQrPairing, parseDtlsFingerprint,
  makeDtlsProof, verifyDtlsProof
} from "../public/remote-dtls-qr.mjs";

const id = "A".repeat(32);
const otherId = "B".repeat(32);
const fp = Array.from({ length: 32 }, (_, i) =>
  i.toString(16).padStart(2, "0").toUpperCase()).join(":");
const otherFp = Array.from({ length: 32 }, (_, i) =>
  (255 - i).toString(16).padStart(2, "0").toUpperCase()).join(":");
const offer = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 " + fp +
  "\r\na=setup:actpass\r\n";
const answer = "v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 " + otherFp +
  "\r\na=setup:active\r\n";

function pair(now = Date.now()) {
  return createRemoteQrPairing({
    id, phoneToken: "B".repeat(43), expiresAt: now + 120000
  }, "http://127.0.0.1:19873", now);
}

test("QR payload supplies phone-only capability, short-lived secret and strict origin", () => {
  const now = Date.now();
  const data = pair(now);
  assert.equal(parseRemoteQrPairing(data.qrText, id, now).pairingKey, data.pairingKey);
  assert.equal(data.pairingKey.length, 43);
  assert.ok(!data.qrText.includes("browserToken"));
  assert.throws(() => parseRemoteQrPairing(data.qrText, otherId, now), /invalid_or_expired_qr/);
  assert.throws(() => parseRemoteQrPairing(data.qrText, id, now + 120001), /expired/);
  assert.throws(() => createRemoteQrPairing({
    id, phoneToken: "B".repeat(43), expiresAt: now + 1000
  }, "http://evil.example", now), /invalid_qr_origin/);
});

test("offer + answer both carry authenticated DTLS fingerprints and entire SDP", async () => {
  const pairingKey = pair().pairingKey;
  const signedOffer = await makeDtlsProof(pairingKey, id, "offer", offer);
  const verifiedOffer = await verifyDtlsProof(
    pairingKey, id, "offer", offer, signedOffer.qrProof
  );
  assert.equal(verifiedOffer.fingerprint, fp);
  const signedAnswer = await makeDtlsProof(
    pairingKey, id, "answer", answer, verifiedOffer.sdpSha256
  );
  const verifiedAnswer = await verifyDtlsProof(
    pairingKey, id, "answer", answer, signedAnswer.qrProof, verifiedOffer.sdpSha256
  );
  assert.equal(verifiedAnswer.fingerprint, otherFp);
});

test("rejects SDP tamper, fingerprint substitution, wrong QR, role, and session replay", async () => {
  const key = pair().pairingKey;
  const proof = await makeDtlsProof(key, id, "offer", offer);
  const checks = [
    () => verifyDtlsProof(key, id, "offer", offer.replace("actpass", "active"), proof.qrProof),
    () => verifyDtlsProof(key, id, "offer", offer.replace(fp, otherFp), proof.qrProof),
    () => verifyDtlsProof(pair().pairingKey, id, "offer", offer, proof.qrProof),
    () => verifyDtlsProof(key, otherId, "offer", offer, proof.qrProof),
    () => verifyDtlsProof(key, id, "answer", offer, proof.qrProof, "0".repeat(64)),
    () => verifyDtlsProof(key, id, "offer", offer, "A".repeat(43))
  ];
  for (const check of checks) await assert.rejects(check, /dtls_qr_auth_failed/);
});

test("answer is bound to the exact offer and cannot be replayed", async () => {
  const key = pair().pairingKey;
  const one = await makeDtlsProof(key, id, "offer", offer);
  const two = await makeDtlsProof(key, id, "offer", offer.replace("actpass", "active"));
  const reply = await makeDtlsProof(key, id, "answer", answer, one.sdpSha256);
  await assert.rejects(
    () => verifyDtlsProof(key, id, "answer", answer, reply.qrProof, two.sdpSha256),
    /dtls_qr_auth_failed/
  );
});

test("rejects absent, conflicting, or weak SDP fingerprints before authentication", () => {
  assert.throws(() => parseDtlsFingerprint("v=0\r\na=setup:actpass\r\n"), /missing/);
  assert.throws(() => parseDtlsFingerprint(offer.replace("sha-256", "sha-1")), /invalid/);
  assert.throws(() => parseDtlsFingerprint(offer + "a=fingerprint:sha-256 " + otherFp + "\r\n"), /conflicting/);
  assert.equal(parseDtlsFingerprint(offer + "a=fingerprint:sha-256 " + fp + "\r\n"), fp);
});

test("stable WebCrypto transcript matches Android HmacSHA256 test vector", async () => {
  const fixtureFp = Array.from({ length: 32 }, (_, i) =>
    i.toString(16).padStart(2, "0").toUpperCase()).join(":");
  const fixtureSdp = "v=0\r\na=fingerprint:sha-256 " + fixtureFp +
    "\r\na=setup:actpass\r\n";
  const signed = await makeDtlsProof("A".repeat(43), "A".repeat(32), "offer", fixtureSdp);
  assert.equal(signed.sdpSha256,
    "6da262672a5af39ba3c445c0f1fa1b03821562c3e8d0e9aec53e431c0c1ec046");
  assert.equal(signed.qrProof,
    "-kiOC5poJRS3HadMKiUnfO70hn2qK64YL6MsBGg2s5I");
});
