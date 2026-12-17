package com.riccardopinato.inviaalpc.transfer

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * DEBUG ONLY — native v2 DataChannel receiver.
 * All onText/onBinary calls must arrive serially from one ordered DataChannel.
 * A checkpoint is returned only AFTER the Android journal commits bytes+offset.
 * Network loss preserves the partial for a newly QR-authorized session.
 */
class AndroidRemoteV2Receiver(
    private val journal: RemoteV2Journal,
    private val onVerifiedFile: (name: String, file: File, sha256: String) -> Unit
) {
    companion object {
        const val VERSION = 2
        private val UUID_PATTERN =
            Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")
        private val HASH_PATTERN = Regex("[0-9a-f]{64}")
    }
    private var current: RemoteV2Journal.Handle? = null
    private var pendingChunk: Chunk? = null
    private data class Chunk(val id: String, val offset: Long, val size: Int, val sha: String)

    private fun response(type: String, id: String, extra: JSONObject = JSONObject()): String {
        val json = JSONObject().put("v", VERSION).put("type", type).put("id", id)
        val fields = extra.keys()
        while (fields.hasNext()) {
            val name = fields.next()
            json.put(name, extra.get(name))
        }
        val text = json.toString()
        check(text.length <= 2048) { "control_too_large" }
        return text
    }

    fun onText(raw: String): String? {
        require(raw.length in 1..2048) { "control_too_large" }
        val msg = JSONObject(raw)
        require(msg.getInt("v") == VERSION) { "unsupported_protocol_version" }
        val type = msg.getString("type")
        val id = msg.getString("id")
        require(UUID_PATTERN.matches(id)) { "invalid_transfer_id" }
        when (type) {
            "begin" -> {
                check(current == null && pendingChunk == null) { "v2_overlap" }
                require(msg.getInt("chunkSize") == RemoteV2Journal.CHUNK_BYTES) {
                    "wrong_v2_chunk_policy"
                }
                val meta = RemoteV2Journal.Manifest(
                    id, msg.getString("name"), msg.getLong("size"),
                    msg.getString("sha256"), msg.getString("mime")
                )
                meta.validate()
                val handle = journal.open(meta)
                current = handle
                return response("resume", id, JSONObject().put("offset", handle.offset))
            }
            "chunk" -> {
                val handle = current ?: error("v2_missing_begin")
                check(pendingChunk == null) { "v2_duplicate_header" }
                require(handle.manifest.id.equals(id, ignoreCase = true)) { "v2_session_mismatch" }
                val offset = msg.getLong("offset")
                val count = msg.getInt("size")
                val sha = msg.getString("sha256")
                require(count in 1..RemoteV2Journal.CHUNK_BYTES &&
                    offset == handle.offset &&
                    offset >= 0L && offset <= handle.manifest.size &&
                    count <= handle.manifest.size - offset &&
                    HASH_PATTERN.matches(sha)) { "v2_invalid_offset" }
                pendingChunk = Chunk(id, offset, count, sha)
                return null
            }
            "end" -> {
                val handle = current ?: error("v2_missing_begin")
                check(pendingChunk == null &&
                    handle.manifest.id.equals(id, ignoreCase = true) &&
                    handle.offset == handle.manifest.size) { "v2_incomplete_file" }
                val file = handle.finalizeToPrivateFile()
                // If this fails, no positive completion ACK may be produced.
                onVerifiedFile(handle.manifest.name, file, handle.manifest.sha256)
                current = null
                return response("complete", id,
                    JSONObject().put("size", handle.manifest.size)
                        .put("sha256", handle.manifest.sha256))
            }
            "cancel" -> {
                val handle = current ?: return null
                require(handle.manifest.id.equals(id, ignoreCase = true)) {
                    "v2_cancel_wrong_file"
                }
                handle.discardIncomplete()
                current = null
                pendingChunk = null
                return null
            }
            "error" -> {
                // A sender refusal abandons this live receiver without falsely
                // completing any file. Valid partial remains for an authenticated resume.
                current = null
                pendingChunk = null
                return null
            }
            else -> error("unsupported_v2_control")
        }
    }

    fun onBinary(data: ByteArray): String {
        val header = pendingChunk ?: error("unexpected_v2_binary")
        val handle = current ?: error("v2_missing_begin")
        pendingChunk = null
        require(data.size == header.size &&
            MessageDigest.isEqual(
                RemoteV2Journal.digest(data).toByteArray(Charsets.US_ASCII),
                header.sha.toByteArray(Charsets.US_ASCII)
            )) { "v2_chunk_sha_or_size_mismatch" }
        handle.write(data, header.offset)
        return response("checkpoint", header.id, JSONObject().put("offset", handle.offset))
    }

    fun abandonWithoutDeletingPartial() {
        current = null
        pendingChunk = null
    }
}
