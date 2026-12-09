// Cloudflare Workers Free / Durable Objects SQLite: self-contained WebRTC
// signaling for a commercial app with zero mandatory hosting or relay fees.
// Not a file relay: only bounded SDP/ICE text. Default ICE is free STUN-only.
// TURN is opt-in and potentially billable: never auto-enable it.
const TTL = 10 * 60_000;
const MAX_SESSIONS = 64;
const MAX_MESSAGES = 64;
const MAX_BODY_BYTES = 16_384;
const MAX_SIGNAL_BYTES = 8_192;
const MAX_CREATIONS_PER_MINUTE = 12;
const SESSION_ID = /^[A-Za-z0-9_-]{32}$/;
const SECRET = /^[A-Za-z0-9_-]{43}$/;
const KINDS = new Set(["offer", "answer", "ice", "end"]);

const SECURITY = {
  "Cache-Control": "no-store",
  "Referrer-Policy": "no-referrer",
  "X-Content-Type-Options": "nosniff",
  "X-Frame-Options": "DENY",
  "Cross-Origin-Resource-Policy": "same-origin"
};
function json(value, status = 200) {
  return new Response(JSON.stringify(value), {
    status,
    headers: { ...SECURITY, "Content-Type": "application/json; charset=utf-8" }
  });
}
function fail(status = 404) {
  return json({ error: status === 404 ? "not_found" : "request_rejected" }, status);
}
function randomUrl(length) {
  const b = crypto.getRandomValues(new Uint8Array(length));
  return btoa(String.fromCharCode(...b)).replace(/\+/g, "-")
    .replace(/\//g, "_").replace(/=+$/g, "");
}
function equalSecret(actual, expected) {
  if (!SECRET.test(actual ?? "") || !SECRET.test(expected ?? "")) return false;
  let diff = actual.length ^ expected.length;
  for (let i = 0; i < actual.length; i++) diff |= actual.charCodeAt(i) ^ expected.charCodeAt(i);
  return diff === 0;
}
async function boundedBody(request) {
  const declared = request.headers.get("content-length");
  if (declared != null && Number(declared) > MAX_BODY_BYTES) throw new Error("oversize");
  const bytes = new Uint8Array(await request.arrayBuffer());
  if (bytes.length > MAX_BODY_BYTES) throw new Error("oversize");
  return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
}

export class RemoteSessionHub {
  constructor(state, env) { this.state = state; this.env = env; }

  async fetch(req) {
    const url = new URL(req.url);
    const path = url.pathname;
    const now = Date.now();
    const storage = this.state.storage;
    const bearer = req.headers.get("authorization")?.replace(/^Bearer /, "");
    if (path === "/api/remote" && req.method === "POST") {
      // Only the Worker can reach the DO. The Worker sets this header based
      // on Cloudflare's edge-owned client-IP field, not user input.
      const clientId = req.headers.get("x-worker-client-id") || "unknown";
      const rateKey = "rate:" + clientId;
      const rate = await storage.get(rateKey);
      if (rate && rate.until > now && rate.count >= MAX_CREATIONS_PER_MINUTE) return fail(429);
      await storage.put(rateKey, !rate || rate.until <= now
        ? { count: 1, until: now + 60_000 }
        : { count: rate.count + 1, until: rate.until });
      const entries = await storage.list({ prefix: "session:" });
      let active = 0;
      for (const [k,v] of entries) {
        if (v.expiresAt <= now || v.closed) await storage.delete(k);
        else active++;
      }
      if (active >= MAX_SESSIONS) return fail(503);
      const id = randomUrl(24);
      const data = {
        id,
        browserToken: randomUrl(32),
        phoneToken: randomUrl(32),
        expiresAt: now + TTL, nextSeq: 1, messages: []
      };
      await storage.put("session:" + id, data);
      return json({ id, browserToken: data.browserToken, phoneToken: data.phoneToken,
        expiresAt: data.expiresAt }, 201);
    }

    const match = /^\/api\/remote\/([A-Za-z0-9_-]{32})(\/(?:messages|ice))?$/.exec(path);
    if (!match) return fail();
    const id = match[1];
    if (!SESSION_ID.test(id)) return fail();
    const key = "session:" + id;
    const session = await storage.get(key);
    if (!session) return fail();
    if (session.expiresAt <= now || session.closed) {
      await storage.delete(key);
      return fail();
    }
    const role = equalSecret(bearer, session.browserToken) ? "browser"
      : equalSecret(bearer, session.phoneToken) ? "phone" : null;
    if (!role) return fail();

    if (match[2] === "/ice" && req.method === "GET") {
      // Role is internal Worker→DO authorization, never delivered publicly.
      return json({ authorizedRole: role }, 200);
    }
    if (!match[2] && req.method === "DELETE") {
      await storage.delete(key);
      return json({ closed: true }, 200);
    }
    if (match[2] === "/messages" && req.method === "GET") {
      const cursorValue = url.searchParams.get("after");
      const cursor = cursorValue === null ? 0 : Number(cursorValue);
      if (!Number.isSafeInteger(cursor) || cursor < 0 ||
          cursor > session.nextSeq - 1) return fail(400);
      return json({
        nextCursor: session.nextSeq - 1,
        messages: session.messages.filter(m => m.seq > cursor && m.from !== role)
      });
    }
    if (match[2] === "/messages" && req.method === "POST") {
      let body;
      try { body = await boundedBody(req); } catch { return fail(400); }
      if (!KINDS.has(body?.kind) || typeof body.payload !== "string" ||
          body.payload.length < 1 ||
          new TextEncoder().encode(body.payload).length > MAX_SIGNAL_BYTES) return fail(400);
      if (session.messages.length >= MAX_MESSAGES) return fail(429);
      const seq = session.nextSeq++;
      session.messages.push({ seq, from: role, kind: body.kind, payload: body.payload });
      await storage.put(key, session);
      return json({ seq }, 202);
    }
    return fail();
  }
}

const FILES = new Set([
  "/remote-connect.html", "/remote-connect.js", "/remote-browser-peer.mjs",
  "/remote-dtls-qr.mjs", "/remote-ice.mjs", "/remote-file-v2.mjs",
  "/remote-v2-resume-record.mjs", "/remote-opfs-store.mjs",
  "/remote-file-protocol.mjs", "/vendor/qrcode.js",
  "/vendor/sha256.min.mjs"
]);
const NO_STORE = "no-store";
const STUN_URL = "stun:stun.cloudflare.com:3478";

async function iceConfig(env) {
  // Free baseline. Cloudflare documents STUN as free and unlimited.
  if (env.ENABLE_METERED_TURN !== "true") {
    return { urls: [STUN_URL], iceTransportPolicy: "all",
      expiresAt: Date.now() + TTL };
  }
  // Paid usage may occur after the Realtime free allocation (shared with SFU).
  // Explicit opt-in; no fake hard cap based on credential counts.
  if (!/^[A-Za-z0-9_-]{3,100}$/.test(env.CF_TURN_KEY_ID || "") ||
      !env.CF_TURN_API_TOKEN) throw new Error("turn_not_configured");
  const response = await fetch(
    "https://rtc.live.cloudflare.com/v1/turn/keys/" +
      env.CF_TURN_KEY_ID + "/credentials/generate-ice-servers",
    {
      method: "POST",
      headers: { Authorization: "Bearer " + env.CF_TURN_API_TOKEN,
        "Content-Type": "application/json" },
      body: JSON.stringify({ ttl: 900 })
    }
  );
  if (response.status !== 201) throw new Error("turn_upstream_unavailable");
  const body = await response.json();
  const turn = body?.iceServers?.find(c =>
    Array.isArray(c.urls) && c.urls.some(u => /^turns?:/.test(u)));
  if (!turn || !Array.isArray(turn.urls) ||
      turn.urls.length > 10 || turn.urls.some(u => typeof u !== "string" ||
      !/^turns?:[a-zA-Z0-9][a-zA-Z0-9.:-]*(?:\?transport=(?:tcp|udp))?$/.test(u)) ||
      typeof turn.username !== "string" || turn.username.length > 200 ||
      typeof turn.credential !== "string" || turn.credential.length > 256) {
    throw new Error("invalid_turn_response");
  }
  return { urls: turn.urls, username: turn.username,
    credential: turn.credential, iceTransportPolicy: "relay",
    expiresAt: Date.now() + 900_000 };
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.protocol !== "https:" &&
        !(url.hostname === "localhost" || url.hostname === "127.0.0.1"))
      return fail(403);
    if (url.pathname === "/health" && request.method === "GET")
      return json({ ok: true, mode: env.ENABLE_METERED_TURN === "true"
        ? "turn-metered" : "free-stun" });
    if (url.pathname.startsWith("/api/remote")) {
      if (!env.SESSIONS) return fail(503);
      const id = env.SESSIONS.idFromName("send-to-pc-commercial-v1");
      const stub = env.SESSIONS.get(id);
      const headers = new Headers(request.headers);
      // Override any user-provided internal header. Edge IP only; no IP stored
      // in QR, SDP, or a permanent account record.
      headers.set("x-worker-client-id", request.headers.get("cf-connecting-ip") || "unknown");
      const internal = new Request(request, { headers });
      const route = /^\/api\/remote\/([A-Za-z0-9_-]{32})\/ice$/.test(url.pathname)
        && request.method === "GET";
      const resp = await stub.fetch(internal);
      if (!route || resp.status !== 200) return resp;
      try {
        const authorization = await resp.json();
        if (!["browser", "phone"].includes(authorization.authorizedRole)) return fail();
        return json(await iceConfig(env));
      } catch {
        return fail(503);
      }
    }
    if (request.method !== "GET" && request.method !== "HEAD") return fail(405);
    const path = url.pathname === "/remote-connect" ? "/remote-connect.html" : url.pathname;
    if (!FILES.has(path) || !env.ASSETS) return fail();
    const target = new URL(url);
    target.pathname = path;
    const result = await env.ASSETS.fetch(new Request(target.toString(), request));
    if (!result.ok) return fail();
    const headers = new Headers(result.headers);
    headers.set("Cache-Control", NO_STORE);
    headers.set("Referrer-Policy", "no-referrer");
    headers.set("X-Content-Type-Options", "nosniff");
    headers.set("Cross-Origin-Resource-Policy", "same-origin");
    if (path.endsWith(".html")) headers.set("Content-Security-Policy",
      "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
      "img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
    return new Response(result.body, { status: result.status, headers });
  }
};
