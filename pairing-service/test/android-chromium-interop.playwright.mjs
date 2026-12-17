// Proof harness for a local Android emulator ↔ real Chromium browser.
// Requires the separate debug-only Android PR, an emulator with adb, and
// adb reverse to this deliberately loopback-only signaling server.
// No user phone/PC, hosted signaling, STUN/TURN or public Internet.
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { chromium } from "playwright";
import { createApp } from "../server.mjs";

const PORT = 18734;
const origin = "http://127.0.0.1:" + PORT;
const server = createApp({ remoteStaging: true });
await new Promise(resolve => server.listen(PORT, "127.0.0.1", resolve));
const browser = await chromium.launch({ headless: true, args: ["--no-sandbox"] });
const useLocalTurn = Boolean(process.env.CI_TURN_URL_BROWSER);
if (useLocalTurn && (!process.env.CI_TURN_URL_ANDROID ||
    !process.env.CI_TURN_USERNAME || !process.env.CI_TURN_CREDENTIAL)) {
  throw new Error("Missing ephemeral local CI TURN configuration");
}
const iceServers = useLocalTurn ? [{
  urls: process.env.CI_TURN_URL_BROWSER,
  username: process.env.CI_TURN_USERNAME,
  credential: process.env.CI_TURN_CREDENTIAL
}] : [];
const iceTransportPolicy = useLocalTurn ? "relay" : "all";

async function run(command, args, timeoutMs = 100000) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { stdio: ["ignore", "pipe", "pipe"] });
    let text = "";
    const append = chunk => { text += String(chunk).slice(0, 100000); };
    child.stdout.on("data", append);
    child.stderr.on("data", append);
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      reject(new Error(command + " timed out"));
    }, timeoutMs);
    child.on("error", err => { clearTimeout(timer); reject(err); });
    child.on("exit", code => {
      clearTimeout(timer);
      if (code !== 0) return reject(new Error(command + " failed: " + text.slice(-4000)));
      resolve(text);
    });
  });
}

try {
  const page = await browser.newPage();
  const jsErrors = [];
  page.on("pageerror", err => jsErrors.push(err.message));
  assert.equal((await page.goto(origin + "/remote-staging")).status(), 200);
  const session = await page.evaluate(async ({ iceServers, iceTransportPolicy }) => {
    const response = await fetch("/api/remote", { method: "POST" });
    if (!response.ok) throw new Error("Cannot create remote staging session");
    const session = await response.json();
    const { connectRemotePeer } = await import("/remote-browser-peer.mjs");
    const { createRemoteQrPairing } = await import("/remote-dtls-qr.mjs");
    const pairing = createRemoteQrPairing(session, location.origin);
    window.interop = { incoming: null, reverseAck: null, v2Ack: null,
      incomingV2: null, errors: [], states: [] };
    const peer = await connectRemotePeer({
      role: "browser", session, iceServers, iceTransportPolicy,
      pairingKey: pairing.pairingKey, enableV2: true,
      onStatus: status => window.interop.states.push(status),
      onFile: async file => {
        const bytes = new Uint8Array(await file.blob.arrayBuffer());
        const expected = new Uint8Array(98343).map((_, i) => (i * 43 + 17) & 255);
        if (file.name !== "android-to-chromium.bin" ||
            bytes.length !== expected.length ||
            bytes.some((b, i) => b !== expected[i])) {
          throw new Error("Invalid Android binary payload");
        }
        window.interop.incoming = { size: file.blob.size, sha256: file.sha256 };
        // Return from onFile so the Android sender gets its ACK first.
        setTimeout(async () => {
          try {
            const reverse = new Uint8Array(32791).map((_, i) => (i * 19 + 3) & 255);
            const outgoing = new File([reverse], "chromium-to-android.bin", {
              type: "application/octet-stream"
            });
            window.interop.reverseAck = await peer.sendFile(outgoing);
            for (let attempt = 0;
                 attempt < 120 && peer.streaming?.channel.readyState !== "open";
                 attempt++) {
              await new Promise(resolve => setTimeout(resolve, 50));
            }
            if (peer.streaming?.channel.readyState !== "open") {
              throw new Error("v2_channel_not_open");
            }
            const big = new Uint8Array(262183).map((_, i) => (i * 29 + 11) & 255);
            window.interop.v2Ack = await peer.sendFileV2(
              new File([big], "chromium-v2-to-android.bin", {
                type: "application/octet-stream"
              })
            );
          } catch (error) {
            window.interop.errors.push(error.message);
          }
        }, 200);
      },
      onFileV2: async file => {
        const bytes = new Uint8Array(await file.blob.arrayBuffer());
        const expected = new Uint8Array(327935).map((_, i) => (i * 13 + 19) & 255);
        if (file.name !== "interop-native-v2.bin" ||
            bytes.length !== expected.length ||
            bytes.some((b, i) => b !== expected[i])) {
          throw new Error("Android-to-Chromium v2 payload mismatch");
        }
        window.interop.incomingV2 = { size: file.blob.size, sha256: file.sha256 };
      },
      onError: err => window.interop.errors.push(err.message)
    });
    window.interop.peer = peer;
    // CI transfers these exact QR contents to the Android instrumentation
    // without signaling them. This is NOT a real optical QR scan.
    return { session, qrText: pairing.qrText };
  }, { iceServers, iceTransportPolicy });

  // Forward Android loopback HTTP signaling through the emulator to this
  // locally bound Node process. SDP/ICE never leaves this GitHub runner.
  await run("adb", ["reverse", "tcp:" + PORT, "tcp:" + PORT]);
  const qrPayload = Buffer.from(session.qrText, "utf8").toString("base64url");
  const instrumentArgs = [
    "shell", "am", "instrument", "-w",
    "-e", "class", "com.riccardopinato.inviaalpc.transfer.AndroidChromiumInteropInstrumentedTest",
    "-e", "remoteOrigin", origin,
    "-e", "remoteQrPayload", qrPayload
  ];
  if (useLocalTurn) instrumentArgs.push(
    "-e", "remoteTurnUrl", process.env.CI_TURN_URL_ANDROID,
    "-e", "remoteTurnUsername", process.env.CI_TURN_USERNAME,
    "-e", "remoteTurnCredential", process.env.CI_TURN_CREDENTIAL,
    "-e", "remoteForceRelay", "true"
  );
  instrumentArgs.push("com.riccardopinato.inviaalpc.test/androidx.test.runner.AndroidJUnitRunner");
  let instrumented;
  try {
    instrumented = await run("adb", instrumentArgs, 120000);
  } catch (error) {
    // Sanitize runtime diagnostic: only peer states, never SDP/ICE/IP/secrets.
    const diagnostic = await page.evaluate(() => ({
      states: window.interop?.states || [],
      errors: window.interop?.errors || [],
      browserIce: window.interop?.peer?.peer?.iceConnectionState || "unknown"
    }));
    throw new Error("Android/Chromium interop failed: " +
      JSON.stringify(diagnostic) + " | " + error.message);
  }

  // The token is an ephemeral capability; never log the invocation args.
  // `adb shell am instrument -w` reports a JUnit summary (unlike the
  // raw instrumentation protocol). The exact suite and single test must pass.
  assert.match(instrumented, /(?:^|\n)OK \(1 test\)(?:\n|$)/);
  assert.doesNotMatch(instrumented, /FAILURES|AssertionFailedError|INSTRUMENTATION_FAILED|Process crashed/);

  await page.waitForFunction(() =>
    window.interop?.incoming?.size === 98343 &&
    window.interop?.reverseAck?.size === 32791 &&
    window.interop?.v2Ack?.size === 262183 &&
    window.interop?.incomingV2?.size === 327935, null, { timeout: 15000 });
  const result = await page.evaluate(() => ({
    incoming: window.interop.incoming,
    ack: window.interop.reverseAck,
    ackV2: window.interop.v2Ack,
    incomingV2: window.interop.incomingV2,
    errors: window.interop.errors
  }));
  assert.match(result.incoming.sha256, /^[a-f0-9]{64}$/);
  assert.match(result.ack.sha256, /^[a-f0-9]{64}$/);
  assert.match(result.ackV2.sha256, /^[a-f0-9]{64}$/);
  assert.match(result.incomingV2.sha256, /^[a-f0-9]{64}$/);
  assert.deepEqual(result.errors, []);
  assert.deepEqual(jsErrors, []);
  console.log("PASS: Real Android emulator ↔ Chromium RTCDataChannel; 98,343 + 32,791 bytes, SHA256 and ACK.");
  console.log("PASS: Authenticated Chromium v2 streaming → Android native journal; 262,183 bytes, persistent chunks, SHA256 and final ACK.");
  console.log("PASS: Authenticated Android native v2 streaming → real Chromium OPFS; 327,935 bytes, SHA256 and final ACK.");
  await page.evaluate(() => window.interop.peer.close());
  await page.close();
} finally {
  await run("adb", ["reverse", "--remove", "tcp:" + PORT], 10000).catch(() => {});
  await browser.close();
  await new Promise(resolve => server.close(resolve));
}
