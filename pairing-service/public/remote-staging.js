import { connectRemotePeer } from "./remote-browser-peer.mjs";
import { sha256Hex } from "./remote-file-protocol.mjs";
import { createRemoteQrPairing, parseRemoteQrPairing } from "./remote-dtls-qr.mjs";

const button = document.querySelector("#run");
const result = document.querySelector("#result");
const encoder = new TextEncoder();
const digest = array => sha256Hex(array.buffer);

function waitForReady(peer, timeoutMs = 18000) {
  return new Promise((resolve, reject) => {
    const started = Date.now();
    const check = () => {
      if (peer.protocol?.channel.readyState === "open") return resolve();
      if (Date.now() - started > timeoutMs) return reject(new Error("RTC ICE timeout"));
      setTimeout(check, 100);
    };
    check();
  });
}

async function demonstration() {
  const response = await fetch("/api/remote", { method: "POST", cache: "no-store" });
  if (!response.ok) throw new Error("Cannot create isolated signaling session");
  const session = await response.json();
  // Both test peers are on the same host; transport the QR fields in memory
  // solely to exercise the exact proof logic. This is NOT a physical QR scan.
  const pairing = createRemoteQrPairing(session, location.origin);
  const scanned = parseRemoteQrPairing(pairing.qrText, session.id);
  let browser, simulatedPhone;
  try {
    let incoming = null;
    const errors = [];
    const file = new File([
      encoder.encode("Send to PC staging — binary transfer\n"),
      new Uint8Array(96 * 1024).map((_, i) => (i * 43 + 17) & 255)
    ], "staging-proof.bin", { type: "application/octet-stream" });
    const expected = await sha256Hex(await file.arrayBuffer());
    browser = await connectRemotePeer({
      session, role: "browser", pairingKey: pairing.pairingKey, onFile: () => { throw new Error("unexpected browser receiver"); },
      onError: err => errors.push("browser:" + err.message)
    });
    simulatedPhone = await connectRemotePeer({
      session, role: "phone", pairingKey: scanned.pairingKey,
      onFile: async received => {
        incoming = received;
      },
      onError: err => errors.push("phone:" + err.message)
    });
    await Promise.all([waitForReady(browser), waitForReady(simulatedPhone)]);
    const ack = await browser.sendFile(file);
    if (!incoming || incoming.name !== file.name ||
        incoming.blob.size !== file.size ||
        incoming.sha256 !== expected || ack.sha256 !== expected ||
        ack.size !== file.size) {
      throw new Error("SHA-256 or size mismatch");
    }
    const original = new Uint8Array(await file.arrayBuffer());
    const received = new Uint8Array(await incoming.blob.arrayBuffer());
    if (original.length !== received.length ||
        original.some((value, index) => value !== received[index])) {
      throw new Error("Binary payload changed");
    }
    if (errors.length) throw new Error(errors.join(", "));
    return { bytes: file.size, chunks: Math.ceil(file.size / 16384), sha256: expected };
  } finally {
    browser?.close();
    simulatedPhone?.close();
    await fetch("/api/remote/" + session.id, {
      method: "DELETE", headers: { Authorization: "Bearer " + session.browserToken }
    }).catch(() => {});
  }
}

button.addEventListener("click", async () => {
  button.disabled = true;
  result.textContent = "Prova locale WebRTC in corso...";
  try {
    const proof = await demonstration();
    result.textContent = "PASS — due client browser locali, RTCDataChannel binario.\n" +
      "Byte verificati: " + proof.bytes + "\nBlocchi: " + proof.chunks +
      "\nSHA-256: " + proof.sha256 + "\nTelefono Android: NON TESTATO.";
    result.dataset.outcome = "pass";
  } catch (error) {
    result.textContent = "FAIL — " + error.message;
    result.dataset.outcome = "fail";
  } finally { button.disabled = false; }
});
