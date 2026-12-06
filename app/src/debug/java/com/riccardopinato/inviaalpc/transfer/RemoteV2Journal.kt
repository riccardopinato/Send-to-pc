package com.riccardopinato.inviaalpc.transfer

import android.content.Context
import android.os.StatFs
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

/**
 * DEBUG ONLY staging journal for versioned WebRTC v2 transfers.
 *
 * Uses the existing central TransferReliabilityPolicy and FileNameUtils
 * validators, but does NOT reuse the LAN ResumableUploadStore's session
 * namespace: a remote transfer has independent QR/DTLS authorization and
 * must reject changed hash/name on resume. Nothing appears in MediaStore
 * until a separately authorized final user-facing commit path exists.
 */
class RemoteV2Journal(context: Context) {
    companion object {
        const val CHUNK_BYTES = 16 * 1024
        const val MAX_PARTIALS = 8
        private val UUID = Regex(
            "[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}"
        )
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val LOCK = Any()

        fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    data class Manifest(
        val id: String,
        val name: String,
        val size: Long,
        val sha256: String,
        val mime: String = "application/octet-stream"
    ) {
        fun validate() {
            require(UUID.matches(id)) { "invalid_transfer_id" }
            require(TransferReliabilityPolicy.isValidFileSize(size)) { "invalid_file_size" }
            require(SHA256.matches(sha256)) { "invalid_file_hash" }
            require(name.isNotBlank() && name.length <= 120 &&
                !name.contains('/') && !name.contains('\\') &&
                name.none { it.code < 32 } &&
                FileNameUtils.sanitize(name) == name) { "invalid_file_name" }
            require(mime.length <= 100 && mime.none { it.code < 32 }) {
                "invalid_mime"
            }
        }
    }

    private val dir = File(context.noBackupFilesDir, "remote-webrtc-v2")
        .also { require(it.isDirectory || it.mkdirs()) { "no_private_staging_dir" } }

    fun open(manifest: Manifest): Handle = synchronized(LOCK) {
        manifest.validate()
        val id = manifest.id.lowercase(Locale.ROOT)
        val meta = File(dir, "$id.json")
        val data = File(dir, "$id.part")
        var offset: Long
        var completed = false
        if (meta.exists()) {
            require(meta.length() <= 4096L) { "journal_corrupted" }
            val stored = JSONObject(meta.readText(Charsets.UTF_8))
            require(
                stored.getString("id") == id &&
                stored.getString("name") == manifest.name &&
                stored.getLong("size") == manifest.size &&
                stored.getString("sha256") == manifest.sha256 &&
                stored.getString("mime") == manifest.mime
            ) { "resume_manifest_mismatch" }
            offset = stored.getLong("offset")
            completed = stored.getBoolean("completed")
            require(offset >= 0L && offset <= manifest.size &&
                (offset == manifest.size || offset % CHUNK_BYTES == 0L) &&
                (!completed || offset == manifest.size)) { "journal_offset_corrupted" }
            require(data.exists() && data.length() >= offset) { "missing_partial_bytes" }
            if (data.length() > offset) {
                RandomAccessFile(data, "rw").use { it.setLength(offset) }
            }
        } else {
            val partials = dir.listFiles()?.count { it.name.endsWith(".json") } ?: 0
            require(partials < MAX_PARTIALS) { "partial_capacity" }
            val available = StatFs(dir.absolutePath).availableBytes
            require(TransferReliabilityPolicy.hasStorageCapacity(
                available, manifest.size, TransferLimits.STORAGE_HEADROOM_BYTES
            )) { "insufficient_disk_space" }
            require(!data.exists()) { "orphan_partial_requires_cleanup" }
            check(data.createNewFile()) { "cannot_create_partial" }
            offset = 0L
            saveMeta(meta, manifest, id, offset, completed)
        }
        Handle(manifest, id, data, meta, offset, completed)
    }

    inner class Handle internal constructor(
        val manifest: Manifest,
        private val id: String,
        private val data: File,
        private val meta: File,
        initialOffset: Long,
        private var completed: Boolean
    ) {
        var offset: Long = initialOffset
            private set

        fun write(bytes: ByteArray, expectedOffset: Long) = synchronized(LOCK) {
            require(!completed) { "already_completed" }
            require(expectedOffset == offset) { "authoritative_offset_mismatch" }
            require(bytes.isNotEmpty() && bytes.size <= CHUNK_BYTES) { "invalid_chunk_size" }
            require(TransferReliabilityPolicy.isValidChunk(
                manifest.size, expectedOffset, bytes.size.toLong()
            )) { "chunk_outside_file" }
            RandomAccessFile(data, "rw").use { file ->
                file.seek(expectedOffset)
                file.write(bytes)
                file.fd.sync()
            }
            // Only ACK the offset after on-disk bytes + journal have committed.
            val committed = expectedOffset + bytes.size
            saveMeta(meta, manifest, id, committed, completed = false)
            offset = committed
        }

        fun finalizeToPrivateFile(): File = synchronized(LOCK) {
            check(offset == manifest.size && data.length() == manifest.size) {
                "file_incomplete"
            }
            val hash = MessageDigest.getInstance("SHA-256")
            data.inputStream().buffered(256 * 1024).use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            val actual = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (!MessageDigest.isEqual(
                actual.toByteArray(Charsets.US_ASCII),
                manifest.sha256.toByteArray(Charsets.US_ASCII)
            )) {
                data.delete()
                meta.delete()
                error("final_hash_mismatch")
            }
            saveMeta(meta, manifest, id, offset, completed = true)
            completed = true
            data
        }

        fun discardIncomplete() = synchronized(LOCK) {
            if (completed) return@synchronized
            data.delete()
            meta.delete()
        }

        fun isCompleted(): Boolean = completed
    }

    fun cleanupStale(now: Long = System.currentTimeMillis()): Int = synchronized(LOCK) {
        var removed = 0
        dir.listFiles()?.filter { it.name.endsWith(".json") }?.forEach { meta ->
            val id = meta.name.removeSuffix(".json")
            if (!UUID.matches(id)) return@forEach
            val record = runCatching { JSONObject(meta.readText(Charsets.UTF_8)) }.getOrNull()
                ?: return@forEach
            val last = record.optLong("updatedAt", now)
            if (last > now || now - last <= 24L * 3600L * 1000L) return@forEach
            // Keep completed files until the caller chooses export/cleanup;
            // cancel or TTL must not silently delete user-completed data.
            if (record.optBoolean("completed", false)) return@forEach
            val part = File(dir, "$id.part")
            part.delete()
            if (meta.delete()) removed++
        }
        removed
    }

    private fun saveMeta(
        meta: File, manifest: Manifest, id: String, offset: Long, completed: Boolean
    ) {
        val content = JSONObject()
            .put("v", 2).put("id", id).put("name", manifest.name)
            .put("size", manifest.size).put("sha256", manifest.sha256)
            .put("mime", manifest.mime).put("offset", offset)
            .put("completed", completed).put("updatedAt", System.currentTimeMillis())
            .toString().toByteArray(Charsets.UTF_8)
        require(content.size < 4096)
        val temp = File(dir, "$id.json.new")
        FileOutputStream(temp).use { output ->
            output.write(content)
            output.fd.sync()
        }
        check(temp.renameTo(meta)) { "journal_atomic_commit_failed" }
    }
}
