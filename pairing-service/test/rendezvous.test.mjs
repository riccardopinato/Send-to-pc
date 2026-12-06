import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import { createApp } from "../server.mjs";

const server = createApp();
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const base = `http://127.0.0.1:${server.address().port}`;
after(() => server.close());

const pair = () => {
  const keys = crypto.generateKeyPairSync("ec", {
    namedCurve: "prime256v1",
    publicKeyEncoding: { type: "spki", format: "der" },
    privateKeyEncoding: { type: "pkcs8", format: "der" },
  });
  return keys.publicKey.toString("base64url");
};
const json = (body) => ({
  method: "POST",
  headers: { "content-type": "application/json" },
  body: JSON.stringify(body),
});

test("pairing id is one-time and browser read requires secret", async () => {
  const created = await fetch(base + "/api/pair", json({ publicKey: pair() }));
  assert.equal(created.status, 201);
  const { id, browserSecret, expiresAt } = await created.json();
  assert.match(id, /^[\w-]{32}$/);
  assert.ok(expiresAt > Date.now());

  const read = base + "/api/pair/" + id;
  assert.equal((await fetch(read)).status, 404);
  assert.equal((await fetch(read, {
    headers: { authorization: "Bearer unauthorized" }
  })).status, 404);
  assert.deepEqual(await (await fetch(read, {
    headers: { authorization: "Bearer " + browserSecret }
  })).json(), { status: "pending" });

  const submitted = await fetch(read + "/complete", json({
    ephemeralPublicKey: pair(),
    iv: crypto.randomBytes(12).toString("base64url"),
    ciphertext: crypto.randomBytes(64).toString("base64url"),
  }));
  assert.equal(submitted.status, 202);
  assert.equal((await fetch(read + "/complete", json({
    ephemeralPublicKey: pair(),
    iv: crypto.randomBytes(12).toString("base64url"),
    ciphertext: crypto.randomBytes(64).toString("base64url"),
  }))).status, 404);

  const first = await fetch(read, {
    headers: { authorization: "Bearer " + browserSecret }
  });
  assert.equal((await first.json()).status, "paired");
  assert.equal((await fetch(read, {
    headers: { authorization: "Bearer " + browserSecret }
  })).status, 404);
});

test("invalid public keys and envelopes are rejected", async () => {
  assert.equal((await fetch(base + "/api/pair", json({
    publicKey: "not-an-ec-public-key"
  }))).status, 400);
  const created = await (await fetch(
    base + "/api/pair", json({ publicKey: pair() })
  )).json();
  assert.equal((await fetch(base + "/api/pair/" + created.id + "/complete", json({
    ephemeralPublicKey: pair(),
    iv: "invalid",
    ciphertext: "invalid",
  }))).status, 400);
});

test("PC page and QR image are served with strict browser policies", async () => {
  const page = await fetch(base + "/connect");
  assert.equal(page.status, 200);
  assert.match(page.headers.get("content-security-policy"), /connect-src 'self'/);
  assert.match(await page.text(), /Send to PC/);
  const publicKey = pair();
  const created = await (await fetch(
    base + "/api/pair", json({ publicKey })
  )).json();
  const qrPayload = JSON.stringify({
    v: 1, origin: "https://example.test", id: created.id, pub: publicKey
  });
  const denied = await fetch(base + "/api/qr", json({
    qr: qrPayload, browserSecret: "unauthorized"
  }));
  assert.equal(denied.status, 404);
  const qr = await fetch(base + "/api/qr", json({
    qr: qrPayload, browserSecret: created.browserSecret
  }));
  assert.equal(qr.status, 200);
  assert.equal(qr.headers.get("content-type"), "image/png");
  const buffer = Buffer.from(await qr.arrayBuffer());
  assert.equal(buffer.subarray(0, 8).toString("hex"), "89504e470d0a1a0a");
});

test("per-peer creation is bounded by an explicit rate limit", async () => {
  let seenLimited = false;
  for (let index = 0; index < 24; index++) {
    const response = await fetch(base + "/api/pair", json({ publicKey: pair() }));
    if (response.status === 429) {
      seenLimited = true;
      break;
    }
  }
  assert.equal(seenLimited, true);
});
