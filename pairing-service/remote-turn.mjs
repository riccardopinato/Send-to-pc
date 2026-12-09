import crypto from "node:crypto";

// Short-lived Coturn REST credentials. Keep shared secret server-side ONLY.
// Reference: Coturn use-auth-secret / static-auth-secret scheme.
const MAX_TTL_SEC = 20 * 60;
const MIN_SECRET_BYTES = 32;
const MAX_URLS = 3;

export function parseTurnConfig({
  urls = process.env.REMOTE_TURN_URLS ?? "",
  sharedSecret = process.env.REMOTE_TURN_SHARED_SECRET ?? ""
} = {}) {
  const values = urls.split(",").map(s => s.trim()).filter(Boolean);
  if (!values.length || values.length > MAX_URLS ||
      values.some(s => !/^turns?:[a-zA-Z0-9][a-zA-Z0-9.:-]*(?:\?transport=(?:tcp|udp))?$/.test(s))) {
    throw new Error("invalid_turn_urls");
  }
  if (typeof sharedSecret !== "string" ||
      Buffer.byteLength(sharedSecret, "utf8") < MIN_SECRET_BYTES ||
      Buffer.byteLength(sharedSecret, "utf8") > 512) {
    throw new Error("invalid_turn_shared_secret");
  }
  return { urls: values, sharedSecret };
}

export function issueTurnCredentials({ urls, sharedSecret }, sessionId, role, now = Date.now()) {
  if (!/^[A-Za-z0-9_-]{32}$/.test(sessionId) ||
      !["browser", "phone"].includes(role)) throw new Error("invalid_turn_scope");
  const expiresAt = Math.floor(now / 1000) + MAX_TTL_SEC;
  const username = String(expiresAt) + ":" + role + "-" + sessionId;
  const credential = crypto.createHmac("sha1", sharedSecret)
    .update(username, "utf8").digest("base64");
  return {
    urls, username, credential, credentialType: "password",
    expiresAt: expiresAt * 1000, iceTransportPolicy: "relay"
  };
}
