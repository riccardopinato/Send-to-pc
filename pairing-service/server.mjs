import http from "node:http";
import crypto from "node:crypto";
import { readFile } from "node:fs/promises";
import QRCode from "qrcode";
import { RemoteSignaling } from "./remote-signaling.mjs";
import { parseTurnConfig, issueTurnCredentials } from "./remote-turn.mjs";

// Deployment contract: HTTPS must terminate at a trusted reverse proxy.
// Single-process ephemeral rendezvous: never use multiple replicas without
// replacing this map with an atomic/TTL-capable shared store.
const MAX_ACTIVE = 1_000;
const TTL_MS = 120_000;
const MAX_BODY_BYTES = 16_384;
const MAX_CREATIONS_PER_MINUTE = 20;
const sessions = new Map();
const creationWindows = new Map();

function allowCreate(remoteAddress) {
  const now = Date.now();
  const address = remoteAddress || "unknown";
  const entry = creationWindows.get(address);
  if (!entry || now >= entry.expiresAt) {
    creationWindows.set(address, { attempts: 1, expiresAt: now + 60_000 });
    return true;
  }
  if (entry.attempts >= MAX_CREATIONS_PER_MINUTE) return false;
  entry.attempts++;
  return true;
}

function json(res, code, payload) {
  const data = JSON.stringify(payload);
  res.writeHead(code, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(data),
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Content-Security-Policy": "default-src 'none'",
  });
  res.end(data);
}

function reject(res, code) {
  json(res, code, { error: code === 404 ? "not_found" : "request_rejected" });
}

function sweep() {
  const now = Date.now();
  for (const [id, entry] of sessions) {
    if (entry.expiresAt <= now || entry.consumed) sessions.delete(id);
  }
  for (const [address, entry] of creationWindows) {
    if (entry.expiresAt <= now) creationWindows.delete(address);
  }
}

async function bodyJson(req) {
  let total = 0;
  const chunks = [];
  for await (const chunk of req) {
    total += chunk.length;
    if (total > MAX_BODY_BYTES) throw new Error("body_too_large");
    chunks.push(chunk);
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

function validB64Url(value, min, max) {
  return typeof value === "string" &&
    value.length >= min && value.length <= max &&
    /^[A-Za-z0-9_-]+$/.test(value);
}

function bearerValid(provided, expected) {
  if (!validB64Url(provided, 40, 80)) return false;
  const left = Buffer.from(provided);
  const right = Buffer.from(expected);
  return left.length === right.length && crypto.timingSafeEqual(left, right);
}

export function createApp({ remoteStaging = false, remoteWan = false, remoteOrigin = process.env.REMOTE_PUBLIC_ORIGIN, turnConfig } = {}) {
  // WAN opt-in requires explicit, independently configured HTTPS and Coturn.
  // Never enable production endpoints with the old local staging flag.
  if (remoteWan && (!remoteOrigin ||
      !/^https:\/\/[a-zA-Z0-9][a-zA-Z0-9.-]*(?::[0-9]{2,5})?$/.test(remoteOrigin))) {
    throw new Error("invalid_remote_public_origin");
  }
  const requiredTurn = remoteWan ? (turnConfig ?? parseTurnConfig()) : null;
  const enableRemote = (remoteStaging && process.env.NODE_ENV !== "production") || remoteWan;
  const remote = new RemoteSignaling();
  return http.createServer(async (req, res) => {
    // All endpoints are accessed from the same origin. No permissive CORS.
    // Enforce TLS using the reverse proxy's properly configured forwarded proto;
    // never expose the upstream Node port directly to the Internet.
    if (process.env.NODE_ENV === "production" &&
        req.headers["x-forwarded-proto"] !== "https") {
      return reject(res, 403);
    }
    if (remoteWan && (req.headers.host !== new URL(remoteOrigin).host ||
        req.headers["x-forwarded-proto"] !== "https")) {
      return reject(res, 403);
    }
    const pathname = new URL(req.url, "http://localhost").pathname;
    sweep();

    if (req.method === "GET" && (pathname === "/connect" || pathname === "/connect.js")) {
      const isJs = pathname === "/connect.js";
      const file = new URL(isJs ? "./public/connect.js" : "./public/connect.html", import.meta.url);
      const data = await readFile(file);
      res.writeHead(200, {
        "Content-Type": isJs ? "text/javascript; charset=utf-8" : "text/html; charset=utf-8",
        "Content-Length": data.length,
        "Cache-Control": "no-store",
        "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        "X-Content-Type-Options": "nosniff",
        "Referrer-Policy": "no-referrer",
      });
      return res.end(data);
    }

    if (pathname === "/api/qr" && req.method === "POST") {
      try {
        const { qr, browserSecret } = await bodyJson(req);
        if (typeof qr !== "string" || qr.length > 1200 || qr.length < 50) {
          return reject(res, 400);
        }
        const decoded = JSON.parse(qr);
        const session = typeof decoded.id === "string" ? sessions.get(decoded.id) : null;
        if (!session || session.consumed || !bearerValid(browserSecret, session.browserSecret) ||
            decoded.v !== 1 || decoded.pub !== session.publicKey ||
            typeof decoded.origin !== "string" ||
            !/^https:\/\/[^/]+$/i.test(decoded.origin)) {
          return reject(res, 404);
        }
        const data = await QRCode.toBuffer(qr, {
          type: "png", width: 360, margin: 2, errorCorrectionLevel: "M"
        });
        res.writeHead(200, {
          "Content-Type": "image/png",
          "Content-Length": data.length,
          "Cache-Control": "no-store",
          "X-Content-Type-Options": "nosniff",
        });
        return res.end(data);
      } catch {
        return reject(res, 400);
      }
    }

    // Serve only the explicit staging page and its native browser modules.
    // The production route table never includes these entry points.
    if (enableRemote && req.method === "GET") {
      const fileName = {
        "/remote-connect": "remote-connect.html",
        "/remote-connect.js": "remote-connect.js",
        "/remote-ice.mjs": "remote-ice.mjs",
        "/vendor/qrcode.js": "vendor/qrcode.js",
        "/remote-staging": "remote-staging.html",
        "/remote-browser-peer.mjs": "remote-browser-peer.mjs",
        "/remote-dtls-qr.mjs": "remote-dtls-qr.mjs",
        "/remote-file-v2.mjs": "remote-file-v2.mjs",
        "/remote-v2-resume-record.mjs": "remote-v2-resume-record.mjs",
        "/remote-opfs-store.mjs": "remote-opfs-store.mjs",
        "/vendor/sha256.min.mjs": "vendor/sha256.min.mjs",
        "/remote-file-protocol.mjs": "remote-file-protocol.mjs",
        "/remote-staging.js": "remote-staging.js"
      }[pathname];
      if (fileName) {
        const data = await readFile(new URL("./public/" + fileName, import.meta.url));
        res.writeHead(200, {
          "Content-Type": fileName.endsWith(".html") ?
            "text/html; charset=utf-8" : "text/javascript; charset=utf-8",
          "Content-Length": data.length,
          "Cache-Control": "no-store",
          "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
          "X-Content-Type-Options": "nosniff",
          "Referrer-Policy": "no-referrer"
        });
        return res.end(data);
      }
    }

    // Remote WebRTC staging is OFF by default and cannot activate in production.
    // These endpoints only exchange bounded SDP/ICE text. They are NOT file
    // relays and do not provide peer-identity attestation by themselves.
    if (enableRemote && pathname === "/api/remote" && req.method === "POST") {
      if (!allowCreate(req.socket.remoteAddress)) return reject(res, 429);
      const outcome = remote.create();
      return json(res, outcome.status, outcome);
    }

    if (enableRemote) {
      const match = /^\/api\/remote\/([A-Za-z0-9_-]{32})(\/(?:messages|ice))?$/.exec(pathname);
      if (match) {
        const id = match[1];
        const bearer = req.headers.authorization?.replace(/^Bearer /, "");
        if (match[2] === "/ice" && req.method === "GET" && remoteWan) {
          const role = remote.roleFor(id, bearer);
          if (!role) return reject(res, 404);
          return json(res, 200, issueTurnCredentials(requiredTurn, id, role));
        }
        if (match[2] === "/messages" && req.method === "POST") {
          try {
            const payload = await bodyJson(req);
            const outcome = remote.submit(id, bearer, payload);
            return json(res, outcome.status, outcome);
          } catch {
            return reject(res, 400);
          }
        }
        if (match[2] === "/messages" && req.method === "GET") {
          const rawCursor = new URL(req.url, "http://localhost").searchParams.get("after");
          const cursor = rawCursor === null ? 0 : Number(rawCursor);
          const outcome = remote.poll(id, bearer, cursor);
          return json(res, outcome.status, outcome);
        }
        if (match[2] === undefined && req.method === "DELETE") {
          const outcome = remote.close(id, bearer);
          return json(res, outcome.status, outcome);
        }
      }
    }

    if (pathname === "/health" && req.method === "GET") {
      return json(res, 200, { ok: true });
    }

    if (pathname === "/api/pair" && req.method === "POST") {
      if (!allowCreate(req.socket.remoteAddress)) return reject(res, 429);
      if (sessions.size >= MAX_ACTIVE) return reject(res, 503);
      try {
        const { publicKey } = await bodyJson(req);
        if (!validB64Url(publicKey, 80, 200)) return reject(res, 400);
        // Reject malformed SPKI without accepting arbitrary key material.
        const decoded = Buffer.from(publicKey, "base64url");
        const key = crypto.createPublicKey({ key: decoded, format: "der", type: "spki" });
        if (key.asymmetricKeyType !== "ec" ||
            key.asymmetricKeyDetails?.namedCurve !== "prime256v1") {
          return reject(res, 400);
        }
        const id = crypto.randomBytes(24).toString("base64url");
        const browserSecret = crypto.randomBytes(32).toString("base64url");
        const expiresAt = Date.now() + TTL_MS;
        sessions.set(id, { publicKey, browserSecret, expiresAt, envelope: null, consumed: false });
        return json(res, 201, { id, browserSecret, expiresAt });
      } catch {
        return reject(res, 400);
      }
    }

    const read = /^\/api\/pair\/([A-Za-z0-9_-]{32})$/.exec(pathname);
    if (read && req.method === "GET") {
      const session = sessions.get(read[1]);
      if (!session || session.consumed) return reject(res, 404);
      const secret = req.headers.authorization?.replace(/^Bearer /, "");
      if (!bearerValid(secret, session.browserSecret)) return reject(res, 404);
      if (!session.envelope) return json(res, 200, { status: "pending" });
      // One-time consume: no further reads or writes after delivery.
      session.consumed = true;
      sessions.delete(read[1]);
      return json(res, 200, { status: "paired", envelope: session.envelope });
    }

    const write = /^\/api\/pair\/([A-Za-z0-9_-]{32})\/complete$/.exec(pathname);
    if (write && req.method === "POST") {
      const session = sessions.get(write[1]);
      if (!session || session.consumed || session.envelope) return reject(res, 404);
      try {
        const payload = await bodyJson(req);
        if (!validB64Url(payload.ephemeralPublicKey, 80, 200) ||
            !validB64Url(payload.iv, 16, 24) ||
            !validB64Url(payload.ciphertext, 24, 8192)) return reject(res, 400);
        const key = crypto.createPublicKey({
          key: Buffer.from(payload.ephemeralPublicKey, "base64url"),
          format: "der", type: "spki",
        });
        if (key.asymmetricKeyType !== "ec" ||
            key.asymmetricKeyDetails?.namedCurve !== "prime256v1") {
          return reject(res, 400);
        }
        if (Buffer.from(payload.iv, "base64url").length !== 12) return reject(res, 400);
        session.envelope = {
          ephemeralPublicKey: payload.ephemeralPublicKey,
          iv: payload.iv,
          ciphertext: payload.ciphertext,
        };
        return json(res, 202, { status: "accepted" });
      } catch {
        return reject(res, 400);
      }
    }

    return reject(res, 404);
  });
}

if (process.argv[1] && import.meta.url === new URL(`file://${process.argv[1]}`).href) {
  const port = Number(process.env.PORT || 8080);
  const remoteLab = process.env.ENABLE_LOCAL_REMOTE_LAB === "1" &&
    process.env.NODE_ENV !== "production";
  const remoteWanEnabled = process.env.ENABLE_REMOTE_WAN_PILOT === "1";
  // A local development entrypoint, not a deployment switch. The server
  // intentionally binds ONLY 127.0.0.1. Internet exposure requires separate
  // explicit trusted HTTPS reverse-proxy and TURN approvals.
  createApp({ remoteStaging: remoteLab, remoteWan: remoteWanEnabled }).listen(port, "127.0.0.1", () => {
    console.log(`Pairing rendezvous listening on loopback:${port}; remote lab: ${remoteLab ? "enabled" : "off"}`);
  });
}
