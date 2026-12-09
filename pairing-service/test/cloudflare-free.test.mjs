import { test } from "node:test";
import assert from "node:assert/strict";
import worker, { RemoteSessionHub } from "../cloudflare/worker.mjs";

function harness() {
  const values = new Map();
  const storage = {
    async get(k) { return values.get(k); },
    async put(k,v) { values.set(k,structuredClone(v)); },
    async delete(k) { values.delete(k); },
    async list({ prefix }) { return new Map([...values].filter(([k]) => k.startsWith(prefix))); }
  };
  const hub = new RemoteSessionHub({ storage }, {});
  const env = {
    ENABLE_METERED_TURN: "false",
    SESSIONS: { idFromName: x => x, get: () => ({ fetch: req => hub.fetch(req) }) },
    ASSETS: { fetch: async req => new Response("<html>test</html>", { status: 200 }) }
  };
  const base = "https://sendtopc-free-signal.example.workers.dev";
  const request = (path, method = "GET", token = undefined, body = undefined) => {
    const headers = token ? { Authorization: "Bearer " + token } : {};
    return worker.fetch(new Request(base + path, {
      method, headers, ...(body ? { body: JSON.stringify(body) } : {})
    }), env);
  };
  return { values, storage, env, request };
}

test("free commercial worker creates isolated 10-minute bearer sessions", async () => {
  const {request} = harness();
  const r = await request("/api/remote","POST");
  assert.equal(r.status,201);
  const x = await r.json();
  assert.match(x.id,/^[A-Za-z0-9_-]{32}$/);
  assert.match(x.browserToken,/^[A-Za-z0-9_-]{43}$/);
  assert.match(x.phoneToken,/^[A-Za-z0-9_-]{43}$/);
  assert.notEqual(x.browserToken,x.phoneToken);
  assert.ok(x.expiresAt>Date.now() && x.expiresAt<Date.now()+601_000);
  const ice = await request("/api/remote/"+x.id+"/ice","GET",x.browserToken);
  assert.equal(ice.status,200);
  const config = await ice.json();
  assert.deepEqual(config.urls, ["stun:stun.cloudflare.com:3478"]);
  assert.equal(config.iceTransportPolicy, "all");
  assert.ok(config.expiresAt > Date.now());
});

test("STUN-only is free by default even if billing secrets exist; no TURN allocation", async () => {
  const {env, request} = harness();
  env.CF_TURN_KEY_ID="test_turn_key";
  env.CF_TURN_API_TOKEN="test_secret_token";
  const session=await (await request("/api/remote","POST")).json();
  const ice=await (await request("/api/remote/"+session.id+"/ice","GET",session.phoneToken)).json();
  assert.deepEqual(ice.urls,["stun:stun.cloudflare.com:3478"]);
  assert.equal(ice.iceTransportPolicy,"all");
  assert.equal("username" in ice,false);
  assert.equal("credential" in ice,false);
});

test("SDP/ICE signaling is role-bound, ordered, size-limited, and revocable", async () => {
  const {request} = harness();
  const s=await (await request("/api/remote","POST")).json();
  const endpoint="/api/remote/"+s.id;
  assert.equal((await request(endpoint+"/messages","GET")).status,404);
  assert.equal((await request(endpoint+"/ice","GET","X".repeat(43))).status,404);
  assert.equal((await request(endpoint+"/messages","POST",s.browserToken,
    {kind:"offer",payload:"v=0\r\na=fingerprint:sha-256 deadbeef"})).status,202);
  const other=await (await request(endpoint+"/messages?after=0","GET",s.phoneToken)).json();
  assert.deepEqual(other.messages.map(m=>m.kind),["offer"]);
  const same=await (await request(endpoint+"/messages","GET",s.browserToken)).json();
  assert.deepEqual(same.messages,[]);
  assert.equal((await request(endpoint+"/messages","POST",s.phoneToken,
    {kind:"file",payload:"SECRET_FILE"})).status,400);
  assert.equal((await request(endpoint+"/messages","POST",s.phoneToken,
    {kind:"ice",payload:"x".repeat(8193)})).status,400);
  assert.equal((await request(endpoint+"/messages?after=-1","GET",s.phoneToken)).status,400);
  assert.equal((await request(endpoint,"DELETE",s.browserToken)).status,200);
  assert.equal((await request(endpoint+"/messages","GET",s.phoneToken)).status,404);
  assert.equal((await request(endpoint+"/ice","GET",s.browserToken)).status,404);
});

test("session expiry, capacity and rate limits fail closed", async () => {
  const {request,values}=harness();
  const a=await (await request("/api/remote","POST")).json();
  const key="session:"+a.id;
  const stored=values.get(key);
  values.set(key,{...stored,expiresAt:Date.now()-1});
  assert.equal((await request("/api/remote/"+a.id+"/messages","GET",a.browserToken)).status,404);
  let created=0, denied=0;
  for(let i=0;i<20;i++){
    const r=await request("/api/remote","POST");
    if(r.status===201)created++; else if(r.status===429)denied++;
  }
  assert.equal(created,11); // first session consumed this IP's rate slot
  assert.equal(denied,9);
});

test("HTTPS-only routes, strict static allowlist and asset policy",async()=>{
  const {request,env}=harness();
  assert.equal((await request("/admin/secret")).status,404);
  assert.equal((await request("/remote-connect")).status,200);
  const page=await request("/remote-connect");
  assert.match(page.headers.get("content-security-policy"),/connect-src 'self'/);
  assert.equal((await request("/api/remote","GET")).status,404);
  const plain=await worker.fetch(new Request("http://danger.example/api/remote",
    { method:"POST" }), env);
  assert.equal(plain.status,403);
});

test("all Worker responses omit public bearer capabilities and never transfer files", async()=>{
  const {request}=harness();
  const a=await (await request("/api/remote","POST")).json();
  const noToken=await (await request("/api/remote/"+a.id+"/ice")).text();
  assert.equal(noToken.includes(a.phoneToken),false);
  assert.equal((await request("/api/files","POST",a.browserToken,
    {name:"file.txt",payload:"plaintext"})).status,404);
});
