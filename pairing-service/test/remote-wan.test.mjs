import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import http from "node:http";
import { createApp } from "../server.mjs";
import { parseTurnConfig, issueTurnCredentials } from "../remote-turn.mjs";

const original = process.env.NODE_ENV;
process.env.NODE_ENV = "production";
const origin = "https://wan.example.test";
const turnConfig = parseTurnConfig({
  urls: "turn:relay.example.test:3478?transport=udp,turns:relay.example.test:5349?transport=tcp",
  sharedSecret: "a-very-long-test-only-secret-for-coturn-REST-auth"
});
const enabled = createApp({ remoteWan: true, remoteOrigin: origin, turnConfig });
const disabled = createApp({ remoteStaging: true }); // Must remain off in production.
await Promise.all([
  new Promise(resolve => enabled.listen(0, "127.0.0.1", resolve)),
  new Promise(resolve => disabled.listen(0, "127.0.0.1", resolve))
]);
after(() => { enabled.close(); disabled.close(); if (original === undefined) delete process.env.NODE_ENV; else process.env.NODE_ENV = original; });
const base = "http://127.0.0.1:" + enabled.address().port;
const disabledBase = "http://127.0.0.1:" + disabled.address().port;
const proxyHeaders = { host: "wan.example.test", "x-forwarded-proto": "https" };
const bearer = token => ({ ...proxyHeaders, authorization: "Bearer " + token });
function requestViaProxy(url, { method = "GET", headers = {} } = {}) {
  // Node's fetch() rewrites Host to the loopback transport authority.
  // http.request() preserves the Host header of a trusted HTTPS proxy.
  return new Promise((resolve, reject) => {
    const req = http.request(url, {
      method,
      headers: { ...proxyHeaders, ...headers }
    }, res => {
      const chunks = [];
      res.on("data", chunk => chunks.push(chunk));
      res.on("end", () => {
        const payload = Buffer.concat(chunks).toString("utf8");
        resolve({ status: res.statusCode, json: async () => JSON.parse(payload) });
      });
    });
    req.on("error", reject);
    req.end();
  });
}


test("WAN mode fails closed without explicitly configured public HTTPS and Coturn", () => {
  assert.throws(() => createApp({ remoteWan: true, remoteOrigin: "http://wan.example.test", turnConfig }), /invalid_remote_public_origin/);
  assert.throws(() => createApp({ remoteWan: true, remoteOrigin: origin, turnConfig: null }), /invalid_turn/);
  assert.throws(() => parseTurnConfig({ urls: "stun:unsafe.local", sharedSecret: "short" }), /invalid_turn_urls/);
  assert.throws(() => parseTurnConfig({ urls: "turn:relay.test:3478", sharedSecret: "short" }), /invalid_turn_shared_secret/);
});

test("production staging route remains disabled; HTTPS origin and host are mandatory", async () => {
  assert.equal((await fetch(disabledBase + "/api/remote", { method:"POST", headers:proxyHeaders })).status,404);
  assert.equal((await fetch(base + "/api/remote", { method:"POST" })).status,403);
  assert.equal((await fetch(base + "/api/remote", { method:"POST", headers:{host:"evil.test","x-forwarded-proto":"https"} })).status,403);
  assert.equal((await fetch(base + "/api/remote", { method:"POST", headers:{host:"wan.example.test","x-forwarded-proto":"http"} })).status,403);
});

test("capability-scoped TURN credentials are short lived and not shared across roles", async () => {
  const r = await requestViaProxy(base + "/api/remote", { method: "POST" });
  assert.equal(r.status,201);
  const session = await r.json();
  const url = base + "/api/remote/" + session.id + "/ice";
  assert.equal((await requestViaProxy(url)).status,404);
  assert.equal((await requestViaProxy(url, {headers:bearer("invalid")})).status,404);
  const browser = await (await requestViaProxy(url,{headers:bearer(session.browserToken)})).json();
  const phone = await (await requestViaProxy(url,{headers:bearer(session.phoneToken)})).json();
  assert.equal(browser.iceTransportPolicy,"relay");
  assert.deepEqual(browser.urls,turnConfig.urls);
  assert.notEqual(browser.username,phone.username);
  assert.notEqual(browser.credential,phone.credential);
  assert.ok(browser.expiresAt>Date.now() && browser.expiresAt<Date.now()+21*60_000);
  assert.equal(browser.credential,
    crypto.createHmac("sha1",turnConfig.sharedSecret).update(browser.username).digest("base64"));
  assert.equal(JSON.stringify(browser).includes(turnConfig.sharedSecret),false);
  assert.equal((await requestViaProxy(base + "/api/remote/" + session.id,
    { method:"DELETE", headers:bearer(session.browserToken) })).status,200);
  assert.equal((await requestViaProxy(url,{headers:bearer(session.phoneToken)})).status,404);
});

test("direct TURN issuance validates session, role and expiry", () => {
  assert.throws(()=>issueTurnCredentials(turnConfig,"bad","phone"),/invalid_turn_scope/);
  assert.throws(()=>issueTurnCredentials(turnConfig,"x".repeat(32),"admin"),/invalid_turn_scope/);
  const x = issueTurnCredentials(turnConfig,"x".repeat(32),"phone",1000);
  assert.equal(x.expiresAt,1201*1000);
});
