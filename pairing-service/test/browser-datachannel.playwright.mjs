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
  } finally { await new Promise(resolve => prod.close(resolve)); }
} finally {
  await browser.close();
  await new Promise(resolve => server.close(resolve));
}
