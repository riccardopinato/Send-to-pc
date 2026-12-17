// Persistent, NONSECRET upload identity used after a fresh QR/DTLS pairing.
// Never persist the QR key, signaling tokens, SDP, raw file bytes, or MIME
// source handles. The user must deliberately reselect the same local file.
export const REMOTE_V2_RESUME_KEY = "send-to-pc-remote-v2-pending-v1";
export const REMOTE_V2_RESUME_TTL_MS = 24 * 60 * 60 * 1000;
const UUID = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
const SHA = /^[0-9a-f]{64}$/;
const MAX_SIZE = 8 * 1024 * 1024 * 1024;

export function validResumeRecord(value, now = Date.now()) {
  return Boolean(value && value.v === 1 && UUID.test(value.id) &&
    typeof value.name === "string" && value.name.length > 0 &&
    value.name.length <= 255 && typeof value.mime === "string" &&
    value.mime.length <= 100 && Number.isSafeInteger(value.size) &&
    value.size > 0 && value.size <= MAX_SIZE && SHA.test(value.sha256) &&
    Number.isSafeInteger(value.createdAt) &&
    value.createdAt <= now && now - value.createdAt <= REMOTE_V2_RESUME_TTL_MS);
}

export function makeResumeRecord(file, sha256, prior = null, now = Date.now()) {
  if (!(file instanceof Blob) || !SHA.test(sha256) ||
      !Number.isSafeInteger(file.size) || file.size <= 0 ||
      file.size > MAX_SIZE || typeof file.name !== "string" ||
      file.name.length > 255 || typeof file.type !== "string" ||
      file.type.length > 100) {
    throw new Error("invalid_resume_source");
  }
  const exact = validResumeRecord(prior, now) &&
    prior.name === file.name && prior.size === file.size &&
    prior.mime === file.type && prior.sha256 === sha256;
  return {
    v: 1,
    id: exact ? prior.id : crypto.randomUUID(),
    name: file.name,
    size: file.size,
    mime: file.type,
    sha256,
    createdAt: exact ? prior.createdAt : now
  };
}

export function readResumeRecord(storage, now = Date.now()) {
  try {
    const raw = storage.getItem(REMOTE_V2_RESUME_KEY);
    if (!raw || raw.length > 1024) return null;
    const value = JSON.parse(raw);
    return validResumeRecord(value, now) ? value : null;
  } catch {
    return null; // Storage can be disabled by browser privacy settings.
  }
}

export function writeResumeRecord(storage, value) {
  if (!validResumeRecord(value)) throw new Error("invalid_resume_metadata");
  try {
    storage.setItem(REMOTE_V2_RESUME_KEY, JSON.stringify(value));
    return true;
  } catch {
    return false; // In-memory transfer is still safe; restart won't resume.
  }
}

export function clearResumeRecord(storage) {
  try { storage.removeItem(REMOTE_V2_RESUME_KEY); } catch { /* blocked storage */ }
}
