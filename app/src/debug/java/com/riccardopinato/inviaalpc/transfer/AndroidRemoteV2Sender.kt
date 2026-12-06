package com.riccardopinato.inviaalpc.transfer

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/**
 * DEBUG ONLY. Android -> Chromium v2 streaming source, without whole-file
 * allocations. Reads a SAF URI twice (SHA-256 first, transmit second) and
 * never trusts any receiver-supplied offset beyond already sent bytes.
 *
 * The UI must prepare from a still-granted URI for every new QR-authenticated
 * connection. A persistent upload ID may be reused ONLY for a byte-identical
 * (size+SHA256+name) source and a fresh authenticated peer.
 */
class AndroidRemoteV2Sender(
    private val resolver: ContentResolver,
    private val send: (bytes: ByteArray, binary: Boolean) -> Boolean,
    private val isOpen: () -> Boolean,
    private val bufferedBytes: () -> Long,
    private val onProgress: (sent: Long, committed: Long, total: Long) -> Unit = { _, _, _ -> }
) {
    companion object {
        const val CHUNK_BYTES = 16 * 1024
        const val WINDOW_BYTES = 256 * 1024
        private val UUID_PATTERN =
            Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")
        private val HASH_PATTERN = Regex("[0-9a-f]{64}")
        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    data class Prepared(
        val uri: Uri,
        val name: String,
        val mime: String,
        val size: Long,
        val sha256: String
    )

    private data class Pending(
        val id: String,
        val size: Long,
        val hash: String,
        val resume: CompletableDeferred<Long> = CompletableDeferred(),
        val complete: CompletableDeferred<String> = CompletableDeferred(),
        val checkpoints: Channel<Unit> = Channel(Channel.CONFLATED),
        @Volatile var sent: Long = 0L,
        @Volatile var committed: Long = 0L
    )

    @Volatile private var pending: Pending? = null
    val hasPending: Boolean get() = pending != null
    @Volatile private var paused = false
    @Volatile private var disposed = false

    suspend fun prepare(uri: Uri): Prepared {
        check(!disposed) { "sender_closed" }
        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "file.bin"
        val name = FileNameUtils.sanitize(displayName).take(120)
        require(name.isNotEmpty() && !name.contains('/') && !name.contains('\\')) {
            "invalid_v2_name"
        }
        val mime = runCatching { resolver.getType(uri) }.getOrNull()
            ?.takeIf { it.length <= 100 && it.all { c -> c.code in 32..126 } }
            ?: "application/octet-stream"

        val md = MessageDigest.getInstance("SHA-256")
        var count = 0L
        val buffer = ByteArray(256 * 1024)
        resolver.openInputStream(uri)?.use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                require(count <= TransferLimits.MAX_SINGLE_UPLOAD_BYTES - n) {
                    "v2_source_too_large"
                }
                count += n
                md.update(buffer, 0, n)
            }
        } ?: error("v2_source_unavailable")
        require(TransferReliabilityPolicy.isValidFileSize(count)) { "v2_invalid_size" }
        val hash = md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return Prepared(uri, name, mime, count, hash)
    }

    fun onControl(raw: String) {
        require(raw.length in 1..2048) { "v2_control_too_large" }
        val msg = JSONObject(raw)
        require(msg.getInt("v") == 2) { "v2_protocol_version" }
        val state = pending ?: error("v2_unexpected_response")
        require(msg.getString("id") == state.id) { "v2_wrong_transfer_id" }
        when (msg.getString("type")) {
            "resume" -> {
                require(!state.resume.isCompleted && state.sent == 0L) {
                    "duplicate_v2_resume"
                }
                val offset = msg.getLong("offset")
                require(offset >= 0L && offset <= state.size &&
                    (offset == state.size || offset % CHUNK_BYTES == 0L)) {
                    "invalid_v2_resume_offset"
                }
                state.committed = offset
                state.sent = offset
                state.resume.complete(offset)
            }
            "checkpoint" -> {
                require(state.resume.isCompleted) { "checkpoint_before_resume" }
                val offset = msg.getLong("offset")
                require(offset >= state.committed && offset <= state.sent &&
                    (offset == state.size || offset % CHUNK_BYTES == 0L)) {
                    "invalid_v2_checkpoint_offset"
                }
                state.committed = offset
                state.checkpoints.trySend(Unit)
                onProgress(state.sent, state.committed, state.size)
            }
            "complete" -> {
                require(msg.getLong("size") == state.size &&
                    msg.getString("sha256") == state.hash &&
                    state.committed == state.size) { "invalid_v2_complete_ack" }
                state.complete.complete(state.hash)
            }
            "error" -> {
                val reason = IllegalStateException("remote_v2_rejected")
                state.resume.completeExceptionally(reason)
                state.complete.completeExceptionally(reason)
                state.checkpoints.trySend(Unit)
            }
            else -> error("invalid_v2_sender_response")
        }
    }

    private fun sendControl(type: String, data: JSONObject) {
        val message = JSONObject().put("v", 2).put("type", type)
        val fields = data.keys()
        while (fields.hasNext()) {
            val key = fields.next()
            message.put(key, data.get(key))
        }
        val bytes = message.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= 2048 && isOpen() && send(bytes, false)) { "v2_control_send_failed" }
    }

    private suspend fun bufferReady() = withTimeout(20_000) {
        while (!disposed && isOpen() && bufferedBytes() > WINDOW_BYTES.toLong()) delay(20)
        check(!disposed && isOpen()) { "v2_channel_closed" }
    }

    private suspend fun waitCheckpoint(state: Pending, required: Long) {
        withTimeout(30_000) {
            while (state.committed < required && !disposed && isOpen()) {
                state.checkpoints.receive()
            }
        }
        check(!disposed && isOpen() && state.committed >= required) { "v2_checkpoint_lost" }
    }

    private fun skipReadExactly(input: java.io.InputStream, count: Long) {
        val discard = ByteArray(256 * 1024)
        var remaining = count
        while (remaining > 0) {
            val n = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
            check(n > 0) { "v2_source_changed_during_resume" }
            remaining -= n
        }
    }

    suspend fun sendPrepared(
        file: Prepared, id: String = UUID.randomUUID().toString()
    ): String {
        check(!disposed && isOpen()) { "v2_channel_not_ready" }
        check(pending == null) { "v2_send_already_active" }
        require(UUID_PATTERN.matches(id) && HASH_PATTERN.matches(file.sha256) &&
            TransferReliabilityPolicy.isValidFileSize(file.size)) { "v2_invalid_manifest" }

        val state = Pending(id, file.size, file.sha256)
        pending = state
        try {
            sendControl("begin", JSONObject()
                .put("id", id).put("name", file.name)
                .put("size", file.size).put("sha256", file.sha256)
                .put("mime", file.mime).put("chunkSize", CHUNK_BYTES))
            val initial = withTimeout(20_000) { state.resume.await() }
            if (initial < file.size) {
                resolver.openInputStream(file.uri)?.use { input ->
                    skipReadExactly(input, initial)
                    val buffer = ByteArray(CHUNK_BYTES)
                    var offset = initial
                    while (offset < file.size) {
                        while (paused && !disposed && isOpen()) delay(30)
                        check(!disposed && isOpen()) { "v2_channel_lost" }
                        if (offset - state.committed >= WINDOW_BYTES) {
                            waitCheckpoint(state, offset - WINDOW_BYTES + 1)
                        }
                        bufferReady()
                        val size = minOf(CHUNK_BYTES.toLong(), file.size - offset).toInt()
                        var filled = 0
                        while (filled < size) {
                            val n = input.read(buffer, filled, size - filled)
                            check(n > 0) { "v2_short_source" }
                            filled += n
                        }
                        val payload = buffer.copyOf(size)
                        // Publish the limit before the peer can reply.
                        state.sent = offset + size
                        sendControl("chunk", JSONObject()
                            .put("id", id).put("offset", offset)
                            .put("size", size).put("sha256", sha256(payload)))
                        check(send(payload, true)) { "v2_binary_send_failed" }
                        offset += size
                        onProgress(offset, state.committed, file.size)
                    }
                    // If the source grew after hashing, deny final confirmation.
                    check(input.read() == -1) { "v2_source_grew_after_hash" }
                } ?: error("v2_source_reopen_failed")
            }
            waitCheckpoint(state, file.size)
            sendControl("end", JSONObject().put("id", id))
            return withTimeout(120_000) { state.complete.await() }
        } catch (error: Exception) {
            runCatching {
                if (isOpen()) sendControl("error", JSONObject()
                    .put("id", id).put("code", "sender_failed"))
            }
            throw error
        } finally {
            if (pending === state) pending = null
            state.checkpoints.close()
        }
    }

    fun pause() { paused = true }
    fun resume() { paused = false }

    fun cancel() {
        val state = pending ?: return
        runCatching {
            if (isOpen()) sendControl("cancel", JSONObject().put("id", state.id))
        }
        abort("v2_cancelled")
    }

    fun abort(reason: String = "v2_session_closed") {
        disposed = true
        pending?.let { state ->
            val error = IllegalStateException(reason)
            state.resume.completeExceptionally(error)
            state.complete.completeExceptionally(error)
            state.checkpoints.trySend(Unit)
        }
    }
}
