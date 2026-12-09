import crypto from "node:crypto";

/**
 * In-memory, opt-in WebRTC SDP/ICE signaling only.
 * Does not transfer file bytes, negotiate DTLS, verify peer certificates,
 * discover devices, or expose a public service. Browser/phone must perform
 * an independent authenticated peer binding before opening DataChannel.
 */
const SESSION_TTL_MS = 10 * 60_000;
const MAX_SESSIONS = 64;
const MAX_MESSAGES = 64;
const MAX_SIGNAL_BYTES = 8_192;
const ID_RE = /^[A-Za-z0-9_-]{32}$/;

function matchesSecret(provided, expected) {
  if (typeof provided !== "string" ||
      !/^[A-Za-z0-9_-]{43}$/.test(provided)) return false;
  const left = Buffer.from(provided);
  const right = Buffer.from(expected);
  return left.length === right.length && crypto.timingSafeEqual(left, right);
}

export class RemoteSignaling {
  #sessions = new Map();
  #now;

  constructor({ now = Date.now } = {}) {
    this.#now = now;
  }

  #sweep() {
    const now = this.#now();
    for (const [id, session] of this.#sessions) {
      if (session.expiresAt <= now || session.closed) this.#sessions.delete(id);
    }
  }

  create() {
    this.#sweep();
    if (this.#sessions.size >= MAX_SESSIONS) {
      return { status: 503, error: "capacity_reached" };
    }
    const id = crypto.randomBytes(24).toString("base64url");
    const browserToken = crypto.randomBytes(32).toString("base64url");
    const phoneToken = crypto.randomBytes(32).toString("base64url");
    const expiresAt = this.#now() + SESSION_TTL_MS;
    this.#sessions.set(id, {
      browserToken, phoneToken, expiresAt, closed: false,
      nextSeq: 1, messages: []
    });
    return { status: 201, id, browserToken, phoneToken, expiresAt };
  }

  #authenticate(id, bearer) {
    this.#sweep();
    if (!ID_RE.test(id)) return null;
    const session = this.#sessions.get(id);
    if (!session) return null;
    if (matchesSecret(bearer, session.browserToken)) {
      return { session, role: "browser" };
    }
    if (matchesSecret(bearer, session.phoneToken)) {
      return { session, role: "phone" };
    }
    return null;
  }

  roleFor(id, bearer) {
    return this.#authenticate(id, bearer)?.role ?? null;
  }

  submit(id, bearer, { kind, payload } = {}) {
    const auth = this.#authenticate(id, bearer);
    if (!auth) return { status: 404, error: "not_found" };
    if (!["offer", "answer", "ice", "end"].includes(kind) ||
        typeof payload !== "string" ||
        payload.length < 1 ||
        Buffer.byteLength(payload, "utf8") > MAX_SIGNAL_BYTES) {
      return { status: 400, error: "invalid_signal" };
    }
    if (auth.session.messages.length >= MAX_MESSAGES) {
      return { status: 429, error: "signal_limit" };
    }
    const seq = auth.session.nextSeq++;
    auth.session.messages.push({ seq, from: auth.role, kind, payload });
    return { status: 202, seq };
  }

  poll(id, bearer, after = 0) {
    const auth = this.#authenticate(id, bearer);
    if (!auth) return { status: 404, error: "not_found" };
    if (!Number.isSafeInteger(after) || after < 0 ||
        after > auth.session.nextSeq - 1) {
      return { status: 400, error: "invalid_cursor" };
    }
    const messages = auth.session.messages.filter(event =>
      event.seq > after && event.from !== auth.role
    );
    return {
      status: 200,
      nextCursor: auth.session.nextSeq - 1,
      messages
    };
  }

  close(id, bearer) {
    const auth = this.#authenticate(id, bearer);
    if (!auth) return { status: 404, error: "not_found" };
    auth.session.closed = true;
    this.#sessions.delete(id);
    return { status: 200, closed: true };
  }
}
