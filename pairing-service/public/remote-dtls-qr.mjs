// DEBUG/STAGING ONLY: QR out-of-band secret authenticates WebRTC SDP/DTLS identity.
// No secret is ever submitted to the signaling service. WebRTC itself validates
// the certificate against the SDP fingerprint after this authenticated check.
export const REMOTE_QR_PURPOSE = "send-to-pc-remote-dtls-v1";
const ID = /^[A-Za-z0-9_-]{32}$/;
const SECRET = /^[A-Za-z0-9_-]{43}$/;
const HEX64 = /^[0-9a-f]{64}$/;
const MAX_TTL_MS = 10 * 60_000;
const enc = new TextEncoder();

function decodeSecret(value) {
  if (typeof value !== "string" || !SECRET.test(value)) throw new Error("invalid_qr_secret");
  const base64 = value.replace(/-/g, "+").replace(/_/g, "/") + "=";
  const bytes = typeof atob === "function"
    ? Uint8Array.from(atob(base64), c => c.charCodeAt(0))
    : new Uint8Array(Buffer.from(base64, "base64"));
  if (bytes.length !== 32) throw new Error("invalid_qr_secret");
  return bytes;
}
function encodeSecret(bytes) {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

export function parseDtlsFingerprint(sdp) {
  if (typeof sdp !== "string" || sdp.length < 20 || sdp.length > 200000) {
    throw new Error("invalid_dtls_sdp");
  }
  const lines = sdp.split(/\r?\n/).filter(line => /^a=fingerprint:/i.test(line));
  if (!lines.length) throw new Error("missing_dtls_fingerprint");
  const fps = lines.map(line => {
    const match = /^a=fingerprint:sha-256 ((?:[0-9a-f]{2}:){31}[0-9a-f]{2})$/i.exec(line);
    if (!match) throw new Error("invalid_dtls_fingerprint");
    return match[1].toUpperCase();
  });
  if (fps.some(fp => fp !== fps[0])) throw new Error("conflicting_dtls_fingerprints");
  return fps[0];
}

export function createRemoteQrPairing(session, origin, now = Date.now()) {
  if (!session || !ID.test(session.id) || !SECRET.test(session.phoneToken) ||
      !Number.isSafeInteger(session.expiresAt) ||
      session.expiresAt <= now || session.expiresAt > now + MAX_TTL_MS) {
    throw new Error("invalid_qr_session");
  }
  const url = new URL(origin);
  if (url.origin !== origin || !((url.protocol === "http:" &&
    ["127.0.0.1", "localhost"].includes(url.hostname)) || url.protocol === "https:")) {
    throw new Error("invalid_qr_origin");
  }
  const keyBytes = crypto.getRandomValues(new Uint8Array(32));
  const qr = {
    v: 1, purpose: REMOTE_QR_PURPOSE, origin, id: session.id,
    phoneToken: session.phoneToken, expiresAt: session.expiresAt,
    pairingKey: encodeSecret(keyBytes)
  };
  return { qr, qrText: JSON.stringify(qr), pairingKey: qr.pairingKey };
}

export function parseRemoteQrPairing(qrText, expectedId = null, now = Date.now()) {
  if (typeof qrText !== "string" || qrText.length > 1500) throw new Error("invalid_qr");
  let value;
  try { value = JSON.parse(qrText); } catch { throw new Error("invalid_qr"); }
  if (!value || value.v !== 1 || value.purpose !== REMOTE_QR_PURPOSE ||
      !ID.test(value.id) || (expectedId !== null && value.id !== expectedId) ||
      !SECRET.test(value.phoneToken) ||
      !Number.isSafeInteger(value.expiresAt) ||
      value.expiresAt <= now || value.expiresAt > now + MAX_TTL_MS) {
    throw new Error("invalid_or_expired_qr");
  }
  decodeSecret(value.pairingKey);
  const url = new URL(value.origin);
  if (url.origin !== value.origin || !((url.protocol === "http:" &&
      ["localhost", "127.0.0.1"].includes(url.hostname)) || url.protocol === "https:")) {
    throw new Error("invalid_qr_origin");
  }
  return value;
}

async function sdpDigest(sdp) {
  parseDtlsFingerprint(sdp);
  const bytes = await crypto.subtle.digest("SHA-256", enc.encode(sdp));
  return [...new Uint8Array(bytes)].map(b => b.toString(16).padStart(2, "0")).join("");
}

async function macKey(pairingKey) {
  return crypto.subtle.importKey("raw", decodeSecret(pairingKey),
    { name: "HMAC", hash: "SHA-256" }, false, ["sign", "verify"]);
}

function transcript(id, kind, fingerprint, currentDigest, offerDigest) {
  if (!ID.test(id) || !["offer", "answer"].includes(kind) ||
      !HEX64.test(currentDigest) ||
      (kind === "answer" && (typeof offerDigest !== "string" || !HEX64.test(offerDigest))) ||
      (kind === "offer" && offerDigest !== null)) throw new Error("invalid_auth_transcript");
  return enc.encode([REMOTE_QR_PURPOSE, id, kind, fingerprint, currentDigest,
    offerDigest ?? "-"].join("\n"));
}

export async function makeDtlsProof(pairingKey, id, kind, sdp, offerDigest = null) {
  const fingerprint = parseDtlsFingerprint(sdp);
  const hash = await sdpDigest(sdp);
  const bytes = await crypto.subtle.sign("HMAC", await macKey(pairingKey),
    transcript(id, kind, fingerprint, hash, offerDigest));
  return { qrProof: encodeSecret(new Uint8Array(bytes)), sdpSha256: hash, fingerprint };
}

export async function verifyDtlsProof(pairingKey, id, kind, sdp, qrProof, offerDigest = null) {
  if (typeof qrProof !== "string" || !SECRET.test(qrProof)) {
    throw new Error("dtls_qr_auth_failed");
  }
  const fingerprint = parseDtlsFingerprint(sdp);
  const hash = await sdpDigest(sdp);
  const ok = await crypto.subtle.verify("HMAC", await macKey(pairingKey),
    decodeSecret(qrProof), transcript(id, kind, fingerprint, hash, offerDigest));
  if (!ok) throw new Error("dtls_qr_auth_failed");
  return { sdpSha256: hash, fingerprint };
}
