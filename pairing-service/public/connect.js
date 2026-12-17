const button = document.querySelector("#new");
const qrImage = document.querySelector("#qr");
const statusLine = document.querySelector("#status");
const result = document.querySelector("#result");
const localLink = document.querySelector("#local-url");
const fingerprint = document.querySelector("#fingerprint");
const encoder = new TextEncoder();
let current = 0;

function b64url(bytes) {
  let binary = "";
  for (const byte of new Uint8Array(bytes)) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function unb64url(str) {
  const standard = str.replace(/-/g, "+").replace(/_/g, "/");
  const binary = atob(standard.padEnd(Math.ceil(standard.length / 4) * 4, "="));
  return Uint8Array.from(binary, ch => ch.charCodeAt(0));
}

async function decryptEnvelope(privateKey, id, envelope) {
  const ephemeral = await crypto.subtle.importKey(
    "spki", unb64url(envelope.ephemeralPublicKey),
    { name: "ECDH", namedCurve: "P-256" }, false, []
  );
  const secret = await crypto.subtle.deriveBits(
    { name: "ECDH", public: ephemeral }, privateKey, 256
  );
  const hkdf = await crypto.subtle.importKey("raw", secret, "HKDF", false, ["deriveKey"]);
  const key = await crypto.subtle.deriveKey(
    { name: "HKDF", hash: "SHA-256", salt: encoder.encode(id),
      info: encoder.encode("send-to-pc-pair-v1") },
    hkdf, { name: "AES-GCM", length: 256 }, false, ["decrypt"]
  );
  const plain = await crypto.subtle.decrypt(
    { name: "AES-GCM", iv: unb64url(envelope.iv),
      additionalData: encoder.encode(id), tagLength: 128 },
    key, unb64url(envelope.ciphertext)
  );
  return JSON.parse(new TextDecoder().decode(plain));
}

function validateLocalSession(value) {
  const url = new URL(value.url);
  // Only private IPv4 addresses can be advertised by this feature.
  const numbers = url.hostname.split(".").map(Number);
  const local = numbers.length === 4 && numbers.every(n => Number.isInteger(n) && n >= 0 && n <= 255) &&
    (numbers[0] === 10 ||
      (numbers[0] === 172 && numbers[1] >= 16 && numbers[1] <= 31) ||
      (numbers[0] === 192 && numbers[1] === 168));
  if (url.protocol !== "https:" || !local ||
      !/^\/s\/[A-Za-z0-9_-]{20,}$/.test(url.pathname) ||
      !/^(?:[0-9A-F]{2}:){31}[0-9A-F]{2}$/i.test(value.fingerprint)) {
    throw new Error("Risposta di associazione non valida");
  }
  return url.href;
}

function delay(ms) { return new Promise(resolve => setTimeout(resolve, ms)); }
async function requestJson(path, opts) {
  const res = await fetch(path, { ...opts, cache: "no-store" });
  if (!res.ok) throw new Error(`Server: HTTP ${res.status}`);
  return res.json();
}

button.addEventListener("click", async () => {
  const run = ++current;
  button.disabled = true;
  qrImage.hidden = true;
  result.hidden = true;
  statusLine.textContent = "Generazione di un QR temporaneo...";
  try {
    if (!window.isSecureContext || !crypto.subtle) {
      throw new Error("Il sito deve essere aperto via HTTPS.");
    }
    const keys = await crypto.subtle.generateKey(
      { name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]
    );
    const pub = b64url(await crypto.subtle.exportKey("spki", keys.publicKey));
    const session = await requestJson("/api/pair", {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ publicKey: pub })
    });
    const data = JSON.stringify({ v: 1, origin: location.origin, id: session.id, pub });
    const qrRes = await fetch("/api/qr", {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ qr: data, browserSecret: session.browserSecret })
    });
    if (!qrRes.ok) throw new Error("Impossibile creare il QR");
    qrImage.src = URL.createObjectURL(await qrRes.blob());
    qrImage.hidden = false;
    statusLine.textContent = "Inquadra il QR con il telefono (scade entro 2 minuti).";

    while (run === current && Date.now() < session.expiresAt) {
      await delay(1500);
      if (run !== current) break;
      const response = await requestJson(
        `/api/pair/${session.id}`,
        { headers: { Authorization: `Bearer ${session.browserSecret}` } }
      );
      if (response.status !== "paired") continue;
      const received = await decryptEnvelope(keys.privateKey, session.id, response.envelope);
      const local = validateLocalSession(received);
      localLink.href = local;
      localLink.textContent = local;
      fingerprint.textContent = received.fingerprint;
      result.hidden = false;
      qrImage.hidden = true;
      statusLine.textContent = "Telefono associato. Verifica il certificato e apri il collegamento.";
      return;
    }
    if (run === current) statusLine.textContent = "QR scaduto. Crea un nuovo QR.";
  } catch (error) {
    if (run === current) statusLine.textContent = `Collegamento non riuscito: ${error.message}`;
  } finally {
    if (run === current) button.disabled = false;
  }
});
