import { RemoteFileProtocol } from "./remote-file-protocol.mjs";
import { makeDtlsProof, verifyDtlsProof } from "./remote-dtls-qr.mjs";
import { RemoteFileProtocolV2 } from "./remote-file-v2.mjs";
import { RemoteOpfsStore } from "./remote-opfs-store.mjs";

/**
 * Browser WebRTC peer used only by local staging and isolated browser tests.
 * No public STUN/TURN: ICE host candidates work on the same local host only.
 * A production app must bind its DTLS fingerprint to authenticated QR pairing
 * and use a controlled STUN/TURN configuration.
 */
export async function connectRemotePeer({
  session, role, base = location.origin, onFile, onStatus = () => {}, onError = () => {},
  iceServers = [], iceTransportPolicy = "all", pairingKey,
  enableV2 = false, onFileV2 = onFile
}) {
  if (!["browser", "phone"].includes(role)) throw new Error("invalid_role");
  if (!session || !/^[A-Za-z0-9_-]{32}$/.test(session.id)) {
    throw new Error("invalid_session");
  }
  const token = role === "browser" ? session.browserToken : session.phoneToken;
  if (!/^[A-Za-z0-9_-]{43}$/.test(token || "")) {
    throw new Error("missing_pairing_capability");
  }
  // Required even for staging: a bearer signaling token alone is NOT
  // sufficient to authorize the remote DTLS identity. The secret only
  // crosses devices via the explicit QR pairing payload, never signaling.
  if (typeof pairingKey !== "string" ||
      !/^[A-Za-z0-9_-]{43}$/.test(pairingKey)) {
    throw new Error("dtls_qr_pairing_required");
  }
  const endpoint = new URL("/api/remote/" + session.id, base);
  // Explicit staging/test injection only. Defaults remain host-only;
  // no provider, credential, or relay is packaged/configured by default.
  if (!Array.isArray(iceServers) || iceServers.length > 4 ||
      !["all", "relay"].includes(iceTransportPolicy)) {
    throw new Error("invalid_staging_ice_configuration");
  }
  const peer = new RTCPeerConnection({ iceServers, iceTransportPolicy });
  let closed = false;
  let polling = false;
  let cursor = 0;
  let remoteDescriptionSet = false;
  let offerSdpSha256 = null;
  let remoteDtlsVerified = false;
  let remoteProtocol = null;
  let remoteV2 = null;
  let localChannel = null;
  let localV2Channel = null;
  const pendingIce = [];

  async function sendSignal(kind, payload) {
    if (closed) return;
    const response = await fetch(endpoint + "/messages", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: "Bearer " + token },
      body: JSON.stringify({ kind, payload }),
      cache: "no-store"
    });
    if (!response.ok) throw new Error("signal_post_" + response.status);
  }

  function attach(channel) {
    if (remoteProtocol) throw new Error("unexpected_additional_channel");
    if (channel.label !== "send-to-pc-file-v1") throw new Error("invalid_datachannel_label");
    channel.binaryType = "arraybuffer";
    remoteProtocol = new RemoteFileProtocol(channel, { onFile, onError });
    channel.addEventListener("open", () => onStatus("datachannel_open"));
    channel.addEventListener("close", () => onStatus("datachannel_closed"));
  }

  function attachV2(channel) {
    if (!enableV2 || remoteV2 ||
        channel.label !== "send-to-pc-file-v2") {
      throw new Error("unexpected_v2_channel");
    }
    const store = new RemoteOpfsStore();
    remoteV2 = new RemoteFileProtocolV2(channel, {
      store, onFile: onFileV2,
      onError,
      onProgress: detail => onStatus(
        "v2_progress_" + detail.direction + "_" +
          (detail.stage || "persisted") + "_" + detail.transferred
      )
    });
    channel.addEventListener("open", () => onStatus("v2_channel_open"));
    channel.addEventListener("close", () => onStatus("v2_channel_closed"));
  }

  peer.ondatachannel = event => {
    try {
      if (event.channel.label === "send-to-pc-file-v2") attachV2(event.channel);
      else attach(event.channel);
    } catch (error) { onError(error); event.channel.close(); }
  };
  peer.onicecandidate = event => {
    if (!event.candidate || closed) return;
    sendSignal("ice", JSON.stringify(event.candidate.toJSON())).catch(onError);
  };
  peer.onconnectionstatechange = () => onStatus("peer_" + peer.connectionState);
  peer.oniceconnectionstatechange = () => onStatus("ice_" + peer.iceConnectionState);

  async function addCandidates() {
    if (!remoteDescriptionSet) return;
    while (pendingIce.length) await peer.addIceCandidate(pendingIce.shift());
  }

  async function processSignal(signal) {
    if (signal.kind === "offer" && role === "phone") {
      const offer = JSON.parse(signal.payload);
      if (offer.type !== "offer" || typeof offer.sdp !== "string") {
        throw new Error("invalid_remote_offer");
      }
      if (remoteDescriptionSet || offerSdpSha256) throw new Error("duplicate_remote_offer");
      const verified = await verifyDtlsProof(
        pairingKey, session.id, "offer", offer.sdp, offer.qrProof
      );
      offerSdpSha256 = verified.sdpSha256;
      await peer.setRemoteDescription({ type: offer.type, sdp: offer.sdp });
      remoteDescriptionSet = true;
      remoteDtlsVerified = true;
      await addCandidates();
      const answer = await peer.createAnswer();
      await peer.setLocalDescription(answer);
      const local = peer.localDescription.toJSON();
      const proof = await makeDtlsProof(
        pairingKey, session.id, "answer", local.sdp, offerSdpSha256
      );
      await sendSignal("answer", JSON.stringify({ ...local, qrProof: proof.qrProof }));
      return;
    }
    if (signal.kind === "answer" && role === "browser") {
      const answer = JSON.parse(signal.payload);
      if (answer.type !== "answer" || typeof answer.sdp !== "string") {
        throw new Error("invalid_remote_answer");
      }
      if (remoteDescriptionSet || !offerSdpSha256) throw new Error("unexpected_remote_answer");
      await verifyDtlsProof(
        pairingKey, session.id, "answer", answer.sdp, answer.qrProof, offerSdpSha256
      );
      await peer.setRemoteDescription({ type: answer.type, sdp: answer.sdp });
      remoteDescriptionSet = true;
      remoteDtlsVerified = true;
      await addCandidates();
      return;
    }
    if (signal.kind === "ice") {
      const value = JSON.parse(signal.payload);
      if (!value || typeof value.candidate !== "string") throw new Error("bad_ice_candidate");
      pendingIce.push(value);
      await addCandidates();
      return;
    }
    if (signal.kind === "end") {
      close();
      return;
    }
    throw new Error("unexpected_signal_role");
  }

  async function pollOnce() {
    if (closed || polling) return;
    polling = true;
    try {
      const response = await fetch(endpoint + "/messages?after=" + cursor, {
        headers: { Authorization: "Bearer " + token }, cache: "no-store"
      });
      if (!response.ok) throw new Error("signal_poll_" + response.status);
      const batch = await response.json();
      if (!Array.isArray(batch.messages)) throw new Error("invalid_signal_response");
      for (const signal of batch.messages) await processSignal(signal);
      cursor = batch.nextCursor;
    } catch (error) {
      onError(error);
      // Any invalid SDP / QR identity proof is terminal for the session:
      // do not retry an untrusted offer or permit the channel to open.
      close();
    } finally { polling = false; }
  }

  // Protect Workers Free and Durable Objects quotas on commercial WAN.
  // Local laboratory runs retain their faster 300ms refresh.
  const interval = setInterval(pollOnce, endpoint.protocol === "https:" ? 1200 : 300);

  function close() {
    if (closed) return;
    closed = true;
    clearInterval(interval);
    remoteProtocol?.close();
    remoteV2?.close();
    localV2Channel?.close();
    localChannel?.close();
    peer.close();
  }

  if (role === "browser") {
    localChannel = peer.createDataChannel("send-to-pc-file-v1", { ordered: true });
    attach(localChannel);
    if (enableV2) {
      localV2Channel = peer.createDataChannel(
        "send-to-pc-file-v2", { ordered: true }
      );
      attachV2(localV2Channel);
    }
    const offer = await peer.createOffer();
    await peer.setLocalDescription(offer);
    const local = peer.localDescription.toJSON();
    const proof = await makeDtlsProof(pairingKey, session.id, "offer", local.sdp);
    offerSdpSha256 = proof.sdpSha256;
    await sendSignal("offer", JSON.stringify({ ...local, qrProof: proof.qrProof }));
  }

  return {
    peer, close,
    get authenticated() { return remoteDtlsVerified && !closed; },
    get protocol() { return remoteDtlsVerified && !closed ? remoteProtocol : null; },
    get streaming() { return remoteDtlsVerified && !closed ? remoteV2 : null; },
    async sendFileV2(file, options = {}) {
      if (!remoteDtlsVerified || closed ||
          !remoteV2 || remoteV2.channel.readyState !== "open") {
        throw new Error("v2_datachannel_not_ready");
      }
      return remoteV2.sendFile(file, options);
    },
    async sendFile(file) {
      if (!remoteDtlsVerified || closed ||
          !remoteProtocol || remoteProtocol.channel.readyState !== "open") {
        throw new Error("datachannel_not_ready");
      }
      return remoteProtocol.sendFile(file);
    }
  };
}
