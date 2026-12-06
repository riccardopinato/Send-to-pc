import { connectRemotePeer } from "./remote-browser-peer.mjs";
import { createRemoteQrPairing } from "./remote-dtls-qr.mjs";

const el = id => document.getElementById(id);
let session = null;
let peer = null;
let latestDownload = null;
let expiresTimer = null;
let busy = false;

function status(message) { el("log").textContent = message; }
function ready(flag) {
  el("file").disabled = !flag;
  el("send").disabled = !flag || busy;
}
async function revoke() {
  const prior = session;
  session = null;
  clearInterval(expiresTimer);
  expiresTimer = null;
  peer?.close();
  peer = null;
  ready(false);
  el("end").disabled = true;
  el("begin").disabled = false;
  el("qr-details").hidden = true;
  el("qr").replaceChildren();
  if (latestDownload) {
    URL.revokeObjectURL(latestDownload);
    latestDownload = null;
  }
  el("download").hidden = true;
  if (prior) {
    await fetch("/api/remote/" + prior.id, {
      method: "DELETE", cache: "no-store",
      headers: { Authorization: "Bearer " + prior.browserToken }
    }).catch(() => {});
  }
}
el("begin").addEventListener("click", async () => {
  if (session) return;
  el("begin").disabled = true;
  status("Creazione della sessione...");
  try {
    if (!window.isSecureContext || !crypto.subtle || typeof QRCode !== "function") {
      throw new Error("Serve un contesto sicuro e il generatore QR locale");
    }
    const result = await fetch("/api/remote", { method: "POST", cache: "no-store" });
    if (!result.ok) throw new Error("Creazione fallita: HTTP " + result.status);
    session = await result.json();
    const pairing = createRemoteQrPairing(session, location.origin);
    // The QR encoder is bundled locally. Neither the QR contents nor its
    // pairingKey are ever posted to the signaling API for image generation.
    new QRCode(el("qr"), {
      text: pairing.qrText, width: 320, height: 320,
      colorDark: "#111827", colorLight: "#ffffff",
      correctLevel: QRCode.CorrectLevel.M
    });
    el("qr-details").hidden = false;
    el("end").disabled = false;
    expiresTimer = setInterval(() => {
      if (!session) return;
      const seconds = Math.max(0, Math.ceil((session.expiresAt - Date.now()) / 1000));
      el("expiry").textContent = "Scadenza tra " + seconds + " secondi";
      if (seconds === 0) {
        revoke().then(() => status("QR scaduto. Crea una nuova associazione."));
      }
    }, 1000);
    peer = await connectRemotePeer({
      role: "browser", session, pairingKey: pairing.pairingKey,
      enableV2: true,
      onFile: async file => {
        if (latestDownload) URL.revokeObjectURL(latestDownload);
        latestDownload = URL.createObjectURL(file.blob);
        const link = el("download");
        link.href = latestDownload;
        link.download = file.name;
        link.textContent = "Salva file ricevuto (" + file.blob.size + " byte)";
        link.hidden = false;
        status("File ricevuto e verificato con SHA-256.");
      },
      onFileV2: async file => {
        if (latestDownload) URL.revokeObjectURL(latestDownload);
        latestDownload = URL.createObjectURL(file.blob);
        const link = el("download");
        link.href = latestDownload;
        link.download = file.name;
        link.textContent = "Salva file v2 verificato (" + file.blob.size + " byte)";
        link.hidden = false;
        status("File v2 ricevuto e verificato con SHA-256, salvato temporaneamente in OPFS.");
      },
      onStatus: message => {
        if (message === "v2_channel_open") {
          status("Peer verificato: streaming v2 disponibile.");
        } else if (message === "datachannel_open") {
          ready(true);
          status("Telefono autenticato, DataChannel pronto.");
        } else if (message === "datachannel_closed" || message === "peer_failed") {
          ready(false);
          status("Collegamento terminato.");
        }
      },
      onError: error => {
        ready(false);
        status("Errore di collegamento: " + error.message);
      }
    });
    status("QR pronto. Inquadralo con il telefono Android debug.");
  } catch (error) {
    status("Errore: " + (error?.message || "non disponibile"));
    await revoke();
  }
});
el("send").addEventListener("click", async () => {
  const file = el("file").files?.[0];
  if (!file || !peer || !peer.authenticated || busy) return;
  const useStreamingV2 = file.size > 16 * 1024 * 1024;
  if (useStreamingV2 && (
      file.size > 8 * 1024 * 1024 * 1024 ||
      peer.streaming?.channel.readyState !== "open"
  )) {
    status("Streaming v2 non disponibile o file oltre il limite di 8 GiB.");
    return;
  }
  busy = true;
  ready(false);
  status("Invio in corso...");
  try {
    const ack = useStreamingV2
      ? await peer.sendFileV2(file)
      : await peer.sendFile(file);
    status("Trasferimento " + (useStreamingV2 ? "v2" : "v1") +
      " confermato: " + ack.size + " byte, SHA-256 " + ack.sha256);
  } catch (error) {
    status("Invio non riuscito: " + error.message);
  } finally {
    busy = false;
    ready(Boolean(peer?.authenticated && peer?.protocol?.channel.readyState === "open"));
  }
});
el("end").addEventListener("click", async () => {
  await revoke();
  status("Sessione revocata. Le credenziali precedenti non sono riutilizzabili.");
});
window.addEventListener("pagehide", () => { peer?.close(); });
