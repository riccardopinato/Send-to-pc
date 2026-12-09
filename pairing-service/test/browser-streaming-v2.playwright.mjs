// Real Chromium RTCDataChannel v2 + OPFS durability smoke.
// No Android, no public TURN, no WAN or physical evidence.
import assert from "node:assert/strict";
import { chromium } from "playwright";
import { createApp } from "../server.mjs";

const server = createApp({ remoteStaging: true });
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const url = "http://127.0.0.1:" + server.address().port;
const browser = await chromium.launch({ headless: true, args: ["--no-sandbox"] });
try {
  const page = await browser.newPage();
  const errors = [];
  page.on("pageerror", e => errors.push(e.message));
  assert.equal((await page.goto(url + "/remote-staging")).status(), 200);
  const proof = await Promise.race([
    page.evaluate(async () => {
      const { RemoteFileProtocolV2, hashBlobStreaming } =
        await import("/remote-file-v2.mjs");
      const { RemoteOpfsStore } = await import("/remote-opfs-store.mjs");
      const storage = new RemoteOpfsStore({
        directoryName: "ci-v2-" + crypto.randomUUID().replaceAll("-", "")
      });
      const a = new RTCPeerConnection({ iceServers: [] });
      const b = new RTCPeerConnection({ iceServers: [] });
      const channel = a.createDataChannel("send-to-pc-file-v2", { ordered: true });
      const received = [];
      const receiverChannel = new Promise(resolve => {
        b.ondatachannel = event => resolve(event.channel);
      });
      const doneIce = peer => peer.iceGatheringState === "complete" ?
        Promise.resolve() : new Promise((resolve, reject) => {
          const timer = setTimeout(() => reject(new Error("ice_timeout")), 15000);
          peer.addEventListener("icegatheringstatechange", () => {
            if (peer.iceGatheringState === "complete") {
              clearTimeout(timer);
              resolve();
            }
          });
        });
      try {
        const offer = await a.createOffer();
        await a.setLocalDescription(offer);
        await doneIce(a);
        await b.setRemoteDescription(a.localDescription);
        const answer = await b.createAnswer();
        await b.setLocalDescription(answer);
        await doneIce(b);
        await a.setRemoteDescription(b.localDescription);
        const remoteChannel = await receiverChannel;
        const protocolErrors = [];
        const sender = new RemoteFileProtocolV2(channel, {
          store: { open: async () => { throw new Error("never receive on sender"); } },
          onError: error => protocolErrors.push("sender:" + error.message)
        });
        const receiver = new RemoteFileProtocolV2(remoteChannel, {
          store: storage, onFile: item => { received.push(item); },
          onError: error => protocolErrors.push("receiver:" + error.message)
        });
        await new Promise((resolve, reject) => {
          const timeout = setTimeout(() => reject(new Error("channel_timeout")), 15000);
          const inspect = () => {
            if (channel.readyState === "open" && remoteChannel.readyState === "open") {
              clearTimeout(timeout);
              resolve();
            } else setTimeout(inspect, 30);
          };
          inspect();
        });
        const bytes = new Uint8Array(1024 * 256 + 39)
          .map((_, i) => (i * 43 + 17) & 255);
        const file = new File([bytes], "v2-opfs-proof.bin", {
          type: "application/octet-stream"
        });
        const sha256 = await hashBlobStreaming(file);
        const ack = await sender.sendFile(file).catch(error => {
          throw new Error("v2_send_failed:" + error.message +
            ";protocolErrors=" + protocolErrors.join(","));
        });
        if (ack.size !== file.size || ack.sha256 !== sha256 ||
            received.length !== 1 || received[0].blob.size !== file.size) {
          throw new Error("v2_opfs_ack_or_file_mismatch");
        }
        const stored = await storage.open({
          id: ack.id, name: "v2-opfs-proof.bin", size: file.size, sha256,
          mime: "application/octet-stream", chunkSize: 16384
        });
        if (stored.offset !== file.size) throw new Error("v2_opfs_offset_not_persisted");
        const saved = new Uint8Array(await (await stored.finalize()).arrayBuffer());
        if (saved.length !== bytes.length || saved.some((item, i) => item !== bytes[i])) {
          throw new Error("opfs_bytes_differ");
        }
        await stored.discard();
        sender.close(); receiver.close();
        return { bytes: file.size, sha256, offset: stored.offset };
      } finally {
        channel.close();
        a.close(); b.close();
      }
    }),
    new Promise((_, reject) => setTimeout(() => reject(new Error("browser_v2_timeout")), 45000))
  ]);
  assert.equal(proof.bytes, 262183);
  assert.match(proof.sha256, /^[0-9a-f]{64}$/);
  assert.equal(proof.offset, proof.bytes);
  assert.deepEqual(errors, [], "Unexpected JS errors in real Chromium v2");
  console.log("PASS: Real Chromium RTCDataChannel v2 + OPFS verified: " +
    proof.bytes + " bytes; persistent offset, SHA-256 and final ACK.");
} finally {
  await browser.close();
  await new Promise(resolve => server.close(resolve));
}
