// Real Chromium RTCPeerConnections, two isolated peers, locally hosted Node.
// Only localhost; no Android, public signaling, STUN/TURN or external network.
import assert from "node:assert/strict";
import { chromium } from "playwright";
import { createApp } from "../server.mjs";

const server = createApp({ remoteStaging: true });
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const url = "http://127.0.0.1:" + server.address().port;
const browser = await chromium.launch({
  headless: true,
  args: ["--no-sandbox", "--disable-dev-shm-usage"]
});
try {
  const page = await browser.newPage();
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  const staging = await page.goto(url + "/remote-staging");
  assert.equal(staging.status(), 200);
  await page.locator("#run").click();
  await page.waitForFunction(() => {
    return ["pass", "fail"].includes(
      document.querySelector("#result")?.dataset.outcome
    );
  }, null, { timeout: 45000 });
  const result = await page.locator("#result").innerText();
  console.log("Chromium real WebRTC staging result:\n" + result);
  assert.match(result, /PASS — due client browser locali/);
  assert.match(result, /Byte verificati: 98342|Byte verificati: 9834[0-9]/);
  assert.match(result, /SHA-256: [a-f0-9]{64}/);
  assert.match(result, /Telefono Android: NON TESTATO/);
  assert.deepEqual(errors, [], "Unexpected browser JavaScript errors");
  await page.close();

  // The actual QR rendered for a physical phone must be generated entirely
  // inside the browser; do not leak the pairingKey to the signaling server.
  const qrPage = await browser.newPage();
  const postBodies = [];
  qrPage.on("request", request => {
    if (request.method() === "POST") postBodies.push(request.postData() || "");
  });
  assert.equal((await qrPage.goto(url + "/remote-connect")).status(), 200);
  await qrPage.locator("#begin").click();
  await qrPage.waitForFunction(() => {
    const image = document.querySelector("#qr img");
    return !document.querySelector("#qr-details").hidden &&
      ((image && image.complete && image.naturalWidth > 0) ||
       document.querySelector("#qr canvas")?.width > 0);
  }, null, { timeout: 15000 });
  assert.equal(await qrPage.locator("#end").isDisabled(), false);
  assert(postBodies.every(body => !body.includes("pairingKey")),
    "The QR pairing key was transmitted to server-side signaling");
  await qrPage.locator("#end").click();
  // Revocation waits for the server-side DELETE; click dispatch alone is
  // not proof that the asynchronous security-sensitive action completed.
  await qrPage.waitForFunction(
    () => document.querySelector("#log")?.textContent?.includes("revocata"),
    null, { timeout: 10000 }
  );
  assert.match(await qrPage.locator("#log").innerText(), /revocata/);
  await qrPage.close();

  const prod = createApp();
  await new Promise(resolve => prod.listen(0, "127.0.0.1", resolve));
  try {
    assert.equal(
      (await fetch("http://127.0.0.1:" + prod.address().port + "/remote-staging")).status,
      404
    );
    assert.equal(
      (await fetch("http://127.0.0.1:" + prod.address().port + "/remote-browser-peer.mjs")).status,
      404
    );
    for (const privatePath of ["/remote-connect", "/remote-connect.js",
      "/remote-v2-resume-record.mjs", "/vendor/qrcode.js"]) {
      assert.equal(
        (await fetch("http://127.0.0.1:" + prod.address().port + privatePath)).status,
        404, "Staging QR leaked into production origin: " + privatePath
      );
    }
  } finally { await new Promise(resolve => prod.close(resolve)); }
} finally {
  await browser.close();
  await new Promise(resolve => server.close(resolve));
}
