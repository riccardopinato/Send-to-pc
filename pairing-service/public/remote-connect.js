import { connectRemotePeer } from "./remote-browser-peer.mjs";
import { fetchRemoteIce } from "./remote-ice.mjs";
import { createRemoteQrPairing } from "./remote-dtls-qr.mjs";
import { hashBlobStreaming } from "./remote-file-v2.mjs";
import {
  makeResumeRecord, readResumeRecord, writeResumeRecord, clearResumeRecord
} from "./remote-v2-resume-record.mjs";

const el = id => document.getElementById(id);
let session = null;
let peer = null;
let latestDownload = null;
let expiresTimer = null;
let busy = false;
let v2Active = false;
let v2Paused = false;
let v2Cancelled = false;
let lastProgressUi = 0;
const storage = (() => {
  try { return sessionStorage; } catch { return null; }
})();
function resumeRecord() { return storage ? readResumeRecord(storage) : null; }
function clearResume() { if (storage) clearResumeRecord(storage); }
function setV2Ui(active) {
  el("v2-controls").hidden = !active;
  el("v2-pause").disabled = !active;
  el("v2-cancel").disabled = !active;
  if (!active) {
    v2Active = false;
    v2Paused = false;
    el("v2-pause").textContent = "Pausa";
  }
}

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
  setV2Ui(false);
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
    // Only the explicit HTTPS WAN pilot needs relay-only ICE.
    // Localhost lab remains unchanged for existing emulator regression tests.
    const ice = location.protocol === "https:"
      ? await fetchRemoteIce(session)
      : { iceServers: [], iceTransportPolicy: "all" };
    peer = await connectRemotePeer({
      iceServers: ice.iceServers,
      iceTransportPolicy: ice.iceTransportPolicy,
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
        } else if (message.startsWith("v2_progress_send_committed_") && v2Active) {
          const transferred = Number(message.slice("v2_progress_send_committed_".length));
          const file = el("file").files?.[0];
          if (file && Number.isFinite(transferred) && file.size > 0) {
            el("v2-progress").value = Math.min(100, 100 * transferred / file.size);
            if (performance.now() - lastProgressUi > 250 || transferred === file.size) {
              status("Streaming v2: " + Math.floor(transferred / 1024) +
                " / " + Math.ceil(file.size / 1024) + " KiB verificati dal ricevente.");
              lastProgressUi = performance.now();
            }
          }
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
    status(resumeRecord() ?
      "QR pronto. Per riprendere un file interrotto seleziona nuovamente lo stesso file." :
      "QR pronto. Inquadralo con il telefono Android debug.");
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
  v2Cancelled = false;
  ready(false);
  status("Invio in corso...");
  try {
    let ack;
    if (useStreamingV2) {
      // SHA is recomputed from the user-selected file; a matching ID alone
      // does not permit resuming a different or tampered source.
      const hash = await hashBlobStreaming(file);
      if (v2Cancelled) throw new Error("transfer_cancelled");
      const prior = resumeRecord();
      const record = makeResumeRecord(file, hash, prior);
      if (storage) writeResumeRecord(storage, record);
      v2Active = true;
      el("v2-progress").value = 0;
      setV2Ui(true);
      status(prior?.id === record.id ?
        "Ripresa verificata: richiesta dell'offset persistito al telefono..." :
        "Streaming v2: nuova trasmissione con checkpoint SHA-256.");
      ack = await peer.sendFileV2(file, { id: record.id, sha256: hash });
      if (ack.sha256 !== hash || ack.size !== file.size) {
        throw new Error("v2_ack_mismatch");
      }
      clearResume();
      el("v2-progress").value = 100;
    } else {
      ack = await peer.sendFile(file);
    }
    status("Trasferimento " + (useStreamingV2 ? "v2" : "v1") +
      " confermato: " + ack.size + " byte, SHA-256 " + ack.sha256);
  } catch (error) {
    status(v2Cancelled ?
      "Trasferimento annullato e ID di ripresa eliminato." :
      "Invio non riuscito: " + error.message +
        (useStreamingV2 ? ". Riconnetti con nuovo QR e riseleziona lo stesso file." : ""));
  } finally {
    busy = false;
    setV2Ui(false);
    ready(Boolean(peer?.authenticated && peer?.protocol?.channel.readyState === "open"));
  }
});
el("v2-pause").addEventListener("click", () => {
  if (!v2Active || !peer?.streaming) return;
  v2Paused = !v2Paused;
  if (v2Paused) peer.streaming.pause(); else peer.streaming.resume();
  el("v2-pause").textContent = v2Paused ? "Riprendi" : "Pausa";
  status(v2Paused ? "Streaming v2 in pausa." : "Streaming v2 ripreso.");
});
el("v2-cancel").addEventListener("click", () => {
  if (!v2Active || !peer?.streaming) return;
  v2Cancelled = true;
  clearResume();
  peer.streaming.cancel();
});
el("end").addEventListener("click", async () => {
  await revoke();
  status("Sessione revocata. Le credenziali precedenti non sono riutilizzabili.");
});
window.addEventListener("pagehide", () => { peer?.close(); });
