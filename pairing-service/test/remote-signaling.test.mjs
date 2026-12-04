import { test, after } from "node:test";
import assert from "node:assert/strict";
import { createApp } from "../server.mjs";
import { RemoteSignaling } from "../remote-signaling.mjs";

const enabled = createApp({ remoteStaging: true });
const disabled = createApp();
await Promise.all([
  new Promise(resolve => enabled.listen(0, "127.0.0.1", resolve)),
  new Promise(resolve => disabled.listen(0, "127.0.0.1", resolve))
]);
const base = "http://127.0.0.1:" + enabled.address().port;
const disabledBase = "http://127.0.0.1:" + disabled.address().port;
after(() => { enabled.close(); disabled.close(); });

const json = (body, bearer) => ({
  method: "POST",
  headers: {
    "content-type": "application/json",
    ...(bearer ? { authorization: "Bearer " + bearer } : {})
  },
  body: JSON.stringify(body)
});
const auth = (token) => ({ authorization: "Bearer " + token });

async function create() {
  const response = await fetch(base + "/api/remote", { method: "POST" });
  assert.equal(response.status, 201);
  return response.json();
}

test("remote endpoints remain entirely disabled without explicit staging flag", async () => {
  assert.equal(
    (await fetch(disabledBase + "/api/remote", { method: "POST" })).status, 404
  );
  assert.equal(
    (await fetch(disabledBase + "/api/remote/x/messages")).status, 404
  );
});

test("separate browser/phone capabilities exchange SDP and ICE in both directions", async () => {
  const { id, browserToken, phoneToken, expiresAt } = await create();
  assert.match(id, /^[A-Za-z0-9_-]{32}$/);
  assert.match(browserToken, /^[A-Za-z0-9_-]{43}$/);
  assert.match(phoneToken, /^[A-Za-z0-9_-]{43}$/);
  assert.notEqual(browserToken, phoneToken);
  assert.ok(expiresAt > Date.now());

  const endpoint = base + "/api/remote/" + id + "/messages";
  const unauthorized = await fetch(endpoint, { headers: auth("invalid") });
  assert.equal(unauthorized.status, 404);

  const offer = await fetch(endpoint, json({
    kind: "offer", payload: "v=0\r\no=browser-pc"
  }, browserToken));
  assert.equal(offer.status, 202);
  assert.equal((await offer.json()).seq, 1);

  const browserPoll = await (await fetch(endpoint, {
    headers: auth(browserToken)
  })).json();
  assert.deepEqual(browserPoll.messages, []);
  assert.equal(browserPoll.nextCursor, 1);

  const phonePoll = await (await fetch(endpoint, {
    headers: auth(phoneToken)
  })).json();
  assert.deepEqual(phonePoll.messages, [{
    seq: 1, from: "browser", kind: "offer", payload: "v=0\r\no=browser-pc"
  }]);

  const answer = await fetch(endpoint, json({
    kind: "answer", payload: "v=0\r\no=android"
  }, phoneToken));
  assert.equal(answer.status, 202);
  const ice = await fetch(endpoint, json({
    kind: "ice", payload: JSON.stringify({ candidate: "candidate:1" })
  }, phoneToken));
  assert.equal(ice.status, 202);

  const poll = await (await fetch(endpoint + "?after=1", {
    headers: auth(browserToken)
  })).json();
  assert.equal(poll.nextCursor, 3);
  assert.deepEqual(poll.messages.map(m => m.kind), ["answer", "ice"]);
  const none = await (await fetch(endpoint + "?after=3", {
    headers: auth(browserToken)
  })).json();
  assert.deepEqual(none.messages, []);

  assert.equal((await fetch(base + "/api/remote/" + id, {
    method: "DELETE", headers: auth(browserToken)
  })).status, 200);
  assert.equal((await fetch(endpoint, { headers: auth(phoneToken) })).status, 404);
});

test("session isolation, malformed payload and oversized SDP are rejected", async () => {
  const a = await create();
  const b = await create();
  const endpointA = base + "/api/remote/" + a.id + "/messages";
  const endpointB = base + "/api/remote/" + b.id + "/messages";
  assert.equal((await fetch(endpointA, json({
    kind: "offer", payload: "v=0"
  }, b.phoneToken))).status, 404);
  assert.equal((await fetch(endpointB, json({
    kind: "offer", payload: "v=0"
  }, a.browserToken))).status, 404);
  assert.equal((await fetch(endpointA, json({
    kind: "file", payload: "SENSITIVE_BYTES"
  }, a.browserToken))).status, 400);
  assert.equal((await fetch(endpointA, json({
    kind: "offer", payload: "x".repeat(9000)
  }, a.browserToken))).status, 400);
  assert.equal((await fetch(endpointA + "?after=-1", {
    headers: auth(a.browserToken)
  })).status, 400);
  assert.equal((await fetch(endpointA + "?after=777777", {
    headers: auth(a.browserToken)
  })).status, 400);
});

test("short-lived sessions expire without storing file data or retaining messages", () => {
  let now = 1000;
  const broker = new RemoteSignaling({ now: () => now });
  const a = broker.create();
  assert.equal(a.status, 201);
  assert.equal(broker.submit(a.id, a.browserToken, {
    kind: "offer", payload: "sdp"
  }).status, 202);
  now += 10 * 60_000 + 1;
  assert.equal(broker.poll(a.id, a.phoneToken).status, 404);
  assert.equal(broker.submit(a.id, a.browserToken, {
    kind: "ice", payload: "candidate"
  }).status, 404);
});

test("bounded signaling queues do not allow unbounded ICE candidate flooding", () => {
  const broker = new RemoteSignaling();
  const a = broker.create();
  for (let i = 0; i < 64; i++) {
    assert.equal(broker.submit(a.id, a.phoneToken, {
      kind: "ice", payload: "candidate-" + i
    }).status, 202);
  }
  assert.equal(broker.submit(a.id, a.phoneToken, {
    kind: "ice", payload: "overflow"
  }).status, 429);
});
