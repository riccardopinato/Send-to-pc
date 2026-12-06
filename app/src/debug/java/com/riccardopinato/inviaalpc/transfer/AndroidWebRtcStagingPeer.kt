package com.riccardopinato.inviaalpc.transfer

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DEBUG ONLY staging Android RTCDataChannel peer. This class is not packaged
 * into slim or production release, not user-accessible, and binds no public
 * ICE / TURN provider. No permanent files are written.
 *
 * The signaling callback must be transported by a separately authenticated
 * staging service. This does not yet attest DTLS fingerprint to QR identity.
 */
class AndroidWebRtcStagingPeer(
    context: Context,
    private val isOfferer: Boolean,
    private val onSignal: (kind: String, payload: String) -> Unit,
    private val onFile: (name: String, content: ByteArray, sha256: String) -> Unit,
    private val onStatus: (String) -> Unit = {},
    private val iceServers: List<PeerConnection.IceServer> = emptyList(),
    private val relayOnly: Boolean = false,
    private val qrBinding: RemoteDtlsQrBinding? = null,
    private val onFileV2: ((name: String, file: File, sha256: String) -> Unit)? = null
) : AutoCloseable {
    companion object {
        const val MAX_FILE_SIZE = 16 * 1024 * 1024
        const val CHUNK_SIZE = 16 * 1024
        private val initialized = AtomicBoolean(false)
        private const val CHANNEL_LABEL = "send-to-pc-file-v1"

        private fun initFactory(context: Context) {
            synchronized(initialized) {
                if (initialized.get()) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions
                        .builder(context.applicationContext)
                        .createInitializationOptions()
                )
                initialized.set(true)
            }
        }

        private fun digest(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun cleanName(input: String): String? {
            val name = input.replace('\\', '/').substringAfterLast('/')
                .filter { it.code in 32..126 }
                .trim()
                .take(120)
            return name.takeIf { it.isNotBlank() && it != "." && it != ".." }
        }
    }

    private val factory: PeerConnectionFactory
    private val peer: PeerConnection
    private val closed = AtomicBoolean(false)
    private val queueLock = Any()
    private val earlyIce = mutableListOf<IceCandidate>()
    @Volatile private var remoteSdpSet = false
    @Volatile private var remoteSdpAccepted = false
    @Volatile private var remoteDtlsVerified = false
    @Volatile private var offerSdpSha256: String? = null
    @Volatile private var channel: DataChannel? = null
    @Volatile private var channelV2: DataChannel? = null
    private val receiverV2: AndroidRemoteV2Receiver? =
        if (qrBinding != null && onFileV2 != null)
            AndroidRemoteV2Receiver(RemoteV2Journal(context), onFileV2)
        else null

    private val senderV2: AndroidRemoteV2Sender? = if (qrBinding != null)
        AndroidRemoteV2Sender(
            resolver = context.contentResolver,
            send = { bytes, binary ->
                channelV2?.send(
                    DataChannel.Buffer(ByteBuffer.wrap(bytes), binary)
                ) == true
            },
            isOpen = { v2Ready },
            bufferedBytes = { channelV2?.bufferedAmount() ?: Long.MAX_VALUE },
            onProgress = { sent, committed, total ->
                onStatus("v2_tx_" + sent + "_ack_" + committed + "_of_" + total)
            }
        )
    else null
    @Volatile private var pendingAck: CompletableDeferred<String>? = null
    @Volatile private var pendingAckId: String? = null

    private data class Incoming(
        val id: String,
        val name: String,
        val size: Int,
        val hash: String,
        val data: ByteArrayOutputStream = ByteArrayOutputStream()
    )
    private var incoming: Incoming? = null

    init {
        initFactory(context)
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        val config = PeerConnection.RTCConfiguration(iceServers)
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        config.iceTransportsType = if (relayOnly) PeerConnection.IceTransportsType.RELAY
            else PeerConnection.IceTransportsType.ALL
        peer = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                onStatus("ice_${state.name}")
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidate(candidate: IceCandidate) {
                if (closed.get()) return
                val payload = JSONObject()
                    .put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                onSignal("ice", payload.toString())
            }
            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(dataChannel: DataChannel) {
                if (!isOfferer) bindChannel(dataChannel)
            }
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<MediaStream>) {}
        }) ?: error("No Android WebRTC peer")
        if (isOfferer) {
            val data = peer.createDataChannel(CHANNEL_LABEL, DataChannel.Init())
                ?: error("Could not create ordered WebRTC data channel")
            bindChannel(data)
        }
    }

    val ready: Boolean get() = !closed.get() &&
        (qrBinding == null || remoteDtlsVerified) &&
        channel?.state() == DataChannel.State.OPEN

    val v2Ready: Boolean get() = !closed.get() && remoteDtlsVerified &&
        channelV2?.state() == DataChannel.State.OPEN

    private fun bindChannel(candidate: DataChannel) {
        if (candidate.label() == "send-to-pc-file-v2" && receiverV2 != null) {
            bindV2Channel(candidate)
            return
        }
        if (candidate.label() != CHANNEL_LABEL || channel != null) {
            candidate.close()
            onStatus("rejected_extra_channel")
            return
        }
        candidate.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                onStatus("channel_${candidate.state().name}")
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (closed.get()) return
                if (qrBinding != null && !remoteDtlsVerified) {
                    onStatus("auth_error_before_channel_data")
                    close()
                    return
                }
                val view = buffer.data.slice()
                val bytes = ByteArray(view.remaining())
                view.get(bytes)
                try {
                    if (buffer.binary) onBinary(bytes)
                    else onControl(String(bytes, Charsets.UTF_8))
                } catch (error: Exception) {
                    incoming = null
                    onStatus("file_rejected_${error.message ?: "invalid_frame"}")
                }
            }
        })
        channel = candidate
    }

    private fun bindV2Channel(candidate: DataChannel) {
        if (channelV2 != null || qrBinding == null) {
            candidate.close()
            onStatus("v2_rejected_extra_channel")
            return
        }
        candidate.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                onStatus("v2_channel_" + candidate.state().name)
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (closed.get()) return
                if (!remoteDtlsVerified) {
                    onStatus("v2_auth_error_before_transfer")
                    candidate.close()
                    return
                }
                val data = buffer.data.slice()
                val bytes = ByteArray(data.remaining())
                data.get(bytes)
                try {
                    val receiver = receiverV2 ?: error("v2_unavailable")
                    val reply = if (buffer.binary) {
                        receiver.onBinary(bytes)
                    } else {
                        val raw = String(bytes, Charsets.UTF_8)
                        check(raw.length <= 2048) { "v2_control_too_large" }
                        val kind = JSONObject(raw).getString("type")
                        if (kind == "resume" || kind == "checkpoint" ||
                            kind == "complete" ||
                            (kind == "error" && senderV2?.hasPending == true)) {
                            (senderV2 ?: error("v2_sender_unavailable")).onControl(raw)
                            null
                        } else receiver.onText(raw)
                    }
                    if (reply != null) {
                        check(candidate.send(
                            DataChannel.Buffer(
                                ByteBuffer.wrap(reply.toByteArray(Charsets.UTF_8)), false
                            )
                        )) { "v2_reply_failed" }
                    }
                } catch (_: Exception) {
                    senderV2?.abort("v2_invalid_remote_frame")
                    receiverV2?.abandonWithoutDeletingPartial()
                    onStatus("v2_rejected_invalid_frame")
                    // Fail closed; a new QR-authenticated session can resume
                    // from the last durable checkpoint.
                    candidate.close()
                }
            }
        })
        channelV2 = candidate
    }

    fun startOffer() {
        check(isOfferer && !closed.get())
        peer.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                setLocal(desc)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String) { onStatus("offer_error_$error") }
            override fun onSetFailure(error: String) { onStatus("offer_error_$error") }
        }, MediaConstraints())
    }

    private fun setLocal(description: SessionDescription) {
        peer.setLocalDescription(object : SdpObserver {
            override fun onSetSuccess() {
                try {
                    val kind = if (description.type == SessionDescription.Type.OFFER) "offer" else "answer"
                    val data = JSONObject().put("type", description.type.canonicalForm())
                        .put("sdp", description.description)
                    if (qrBinding != null) {
                        val context = if (kind == "offer") null else offerSdpSha256
                        val proof = qrBinding.proof(kind, description.description, context)
                        if (kind == "offer") {
                            offerSdpSha256 = MessageDigest.getInstance("SHA-256")
                                .digest(description.description.toByteArray(Charsets.UTF_8))
                                .joinToString("") { "%02x".format(it.toInt() and 255) }
                        }
                        data.put("qrProof", proof)
                    }
                    onSignal(kind, data.toString())
                } catch (_: Exception) {
                    onStatus("auth_error_local_sdp")
                    close()
                }
            }
            override fun onCreateSuccess(desc: SessionDescription) {}
            override fun onCreateFailure(error: String) { onStatus("local_sdp_error_$error") }
            override fun onSetFailure(error: String) { onStatus("local_sdp_error_$error") }
        }, description)
    }

    fun receiveSignal(kind: String, json: String) {
        check(!closed.get())
        when (kind) {
            "offer", "answer" -> {
                if ((kind == "offer") == isOfferer) error("wrong_signal_role")
                val sdp = JSONObject(json)
                val type = if (kind == "offer") SessionDescription.Type.OFFER
                    else SessionDescription.Type.ANSWER
                if (sdp.getString("type") != type.canonicalForm()) error("sdp_type_mismatch")
                check(!remoteSdpAccepted) { "duplicate_remote_sdp" }
                val remoteDescription = sdp.getString("sdp")
                if (qrBinding != null) {
                    try {
                        val verified = qrBinding.verify(kind, remoteDescription,
                            sdp.getString("qrProof"),
                            if (kind == "answer") offerSdpSha256 else null)
                        if (kind == "offer") offerSdpSha256 = verified.sdpSha256
                        remoteDtlsVerified = true
                    } catch (_: Exception) {
                        onStatus("auth_error_remote_sdp")
                        close()
                        throw IllegalStateException("dtls_qr_auth_failed")
                    }
                }
                remoteSdpAccepted = true
                peer.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        remoteSdpSet = true
                        synchronized(queueLock) {
                            earlyIce.forEach { peer.addIceCandidate(it) }
                            earlyIce.clear()
                        }
                        if (kind == "offer") {
                            peer.createAnswer(object : SdpObserver {
                                override fun onCreateSuccess(desc: SessionDescription) = setLocal(desc)
                                override fun onSetSuccess() {}
                                override fun onCreateFailure(error: String) { onStatus("answer_error_$error") }
                                override fun onSetFailure(error: String) { onStatus("answer_error_$error") }
                            }, MediaConstraints())
                        }
                    }
                    override fun onCreateSuccess(desc: SessionDescription) {}
                    override fun onCreateFailure(error: String) { onStatus("remote_sdp_error_$error") }
                    override fun onSetFailure(error: String) {
                        remoteDtlsVerified = false
                        onStatus("remote_sdp_error_$error")
                        close()
                    }
                }, SessionDescription(type, remoteDescription))
            }
            "ice" -> {
                val value = JSONObject(json)
                val ice = IceCandidate(
                    value.optString("sdpMid", ""),
                    value.getInt("sdpMLineIndex"),
                    value.getString("candidate")
                )
                synchronized(queueLock) {
                    if (remoteSdpSet) peer.addIceCandidate(ice) else earlyIce.add(ice)
                }
            }
            else -> error("unsupported_signal")
        }
    }

    private fun sendControl(type: String, payload: JSONObject) {
        val content = JSONObject().put("v", 1).put("type", type)
        val keys = payload.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            content.put(key, payload.get(key))
        }
        val bytes = content.toString().toByteArray(Charsets.UTF_8)
        check(channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) == true) {
            "cannot_send_control"
        }
    }

    private fun onBinary(data: ByteArray) {
        val state = incoming ?: error("unexpected_binary")
        require(data.isNotEmpty() && data.size <= CHUNK_SIZE) { "chunk_limit" }
        require(state.data.size() + data.size <= state.size) { "size_exceeded" }
        state.data.write(data)
    }

    private fun onControl(json: String) {
        require(json.length <= 2048) { "control_limit" }
        val control = JSONObject(json)
        require(control.getInt("v") == 1) { "version_mismatch" }
        val id = control.optString("id")
        when (control.getString("type")) {
            "begin" -> {
                require(incoming == null) { "overlapping_files" }
                val name = cleanName(control.getString("name"))
                    ?: error("invalid_file_name")
                val size = control.getInt("size")
                val hash = control.getString("sha256")
                require(size in 0..MAX_FILE_SIZE && Regex("[a-f0-9]{64}").matches(hash)) {
                    "invalid_manifest"
                }
                incoming = Incoming(id, name, size, hash)
            }
            "end" -> {
                val state = incoming ?: error("unexpected_end")
                incoming = null
                require(state.id == id && state.data.size() == state.size) {
                    "incomplete_payload"
                }
                val bytes = state.data.toByteArray()
                val calculated = digest(bytes)
                if (state.hash != calculated) {
                    sendControl("error", JSONObject().put("id", state.id).put("code", "hash_mismatch"))
                    onStatus("hash_mismatch")
                    return
                }
                onFile(state.name, bytes, calculated)
                sendControl("ack", JSONObject().put("id", state.id)
                    .put("size", bytes.size).put("sha256", calculated))
            }
            "ack" -> {
                val expected = pendingAckId
                val promise = pendingAck
                if (expected == id && promise != null) {
                    promise.complete(control.getString("sha256"))
                }
            }
            "error" -> {
                if (pendingAckId == id) pendingAck?.completeExceptionally(
                    IllegalStateException("peer_rejected_${control.optString("code")}")
                )
            }
            else -> error("invalid_control")
        }
    }

    suspend fun sendFile(name: String, bytes: ByteArray): String {
        check(ready) { "channel_not_open" }
        require(bytes.size <= MAX_FILE_SIZE) { "file_too_large" }
        val safeName = cleanName(name) ?: error("invalid_file_name")
        check(pendingAck == null) { "send_already_in_progress" }
        val id = UUID.randomUUID().toString()
        val hash = digest(bytes)
        val promise = CompletableDeferred<String>()
        pendingAckId = id
        pendingAck = promise
        try {
            sendControl("begin", JSONObject().put("id", id).put("name", safeName)
                .put("size", bytes.size).put("sha256", hash)
                .put("mime", "application/octet-stream"))
            var offset = 0
            while (offset < bytes.size) {
                withTimeout(20_000) {
                    while ((channel?.bufferedAmount() ?: Long.MAX_VALUE) > 256 * 1024L) {
                        delay(20)
                    }
                }
                val count = minOf(CHUNK_SIZE, bytes.size - offset)
                val copy = bytes.copyOfRange(offset, offset + count)
                check(channel?.send(DataChannel.Buffer(ByteBuffer.wrap(copy), true)) == true) {
                    "binary_send_failed"
                }
                offset += count
            }
            sendControl("end", JSONObject().put("id", id))
            val ack = withTimeout(20_000) { promise.await() }
            check(ack == hash) { "ack_hash_mismatch" }
            return hash
        } finally {
            pendingAck = null
            pendingAckId = null
        }
    }

    suspend fun prepareFileV2(uri: Uri): AndroidRemoteV2Sender.Prepared {
        check(v2Ready) { "v2_not_ready" }
        return (senderV2 ?: error("v2_sender_not_enabled")).prepare(uri)
    }

    suspend fun sendFileV2(
        prepared: AndroidRemoteV2Sender.Prepared,
        transferId: String = UUID.randomUUID().toString()
    ): String {
        check(v2Ready) { "v2_not_ready" }
        return (senderV2 ?: error("v2_sender_not_enabled"))
            .sendPrepared(prepared, transferId)
    }

    fun pauseFileV2() { senderV2?.pause() }
    fun resumeFileV2() { senderV2?.resume() }
    fun cancelFileV2() { senderV2?.cancel() }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        senderV2?.abort()
        pendingAck?.cancel()
        receiverV2?.abandonWithoutDeletingPartial()
        runCatching { channelV2?.dispose() }
        runCatching { channel?.dispose() }
        runCatching { peer.dispose() }
        runCatching { factory.dispose() }
    }
}
