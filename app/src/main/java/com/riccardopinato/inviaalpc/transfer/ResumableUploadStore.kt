package com.riccardopinato.inviaalpc.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.min

data class ResumableUploadStatus(
    val uploadId: String,
    val displayName: String,
    val mimeType: String?,
    val totalBytes: Long,
    val receivedBytes: Long,
    val contentUri: String?,
    val completed: Boolean,
    val sha256: String?
)

class ResumableUploadStore internal constructor(
    context: Context,
    cleanupOnInit: Boolean,
    private val publishOverride: ((Uri) -> Int)?
) {
    constructor(context: Context) : this(context, true, null)
    internal constructor(context: Context, publishOverride: ((Uri) -> Int)?) :
        this(context, true, publishOverride)
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val prefs =
        app.getSharedPreferences(
            "resumable_uploads",
            Context.MODE_PRIVATE
        )

    private data class Record(
        val uploadId: String,
        val displayName: String,
        val mimeType: String?,
        val totalBytes: Long,
        val receivedBytes: Long,
        val uri: String,
        val expectedSha256: String?,
        val finalSha256: String?,
        val completed: Boolean,
        val updatedAtMillis: Long,
        // A final chunk is already durably staged, but publication may have
        // committed before the provider returned. Never rewrite/delete it.
        val publicationAttempted: Boolean = false,
        val finalChunkSha256: String? = null
    )

    private val records = LinkedHashMap<String, Record>()

    init {
        load()
        if (cleanupOnInit) cleanupForListener()
    }

    /** One ticket for each listening socket. Only the ledger monitor owns it. */
    internal class ListenerMaintenance {
        internal var complete = false
    }

    @Synchronized
    private fun cleanupForListener() {
        cleanupOld()
        cleanupOrphanedPending()
    }

    /** Reserve freshness and maintenance before the specific ledger operation. */
    @Synchronized
    internal fun <T> withListenerMaintenance(
        ticket: ListenerMaintenance,
        isCurrent: () -> Boolean,
        action: ResumableUploadStore.() -> T
    ): T {
        // Check after acquiring the monitor, not before waiting for a provider.
        check(isCurrent()) { "Listener retired" }
        if (!ticket.complete) {
            cleanupForListener()
            ticket.complete = true
        }
        check(isCurrent()) { "Listener retired" }
        return action(this)
    }

    @Synchronized
    fun status(
        uploadId: String
    ): ResumableUploadStatus? {
        return recoverableRecord(uploadId)?.toStatus()
    }

    // Resolve only exact row state. Published or ambiguous rows must never
    // be reopened as writable partials; old checkpoints may predate the fence.
    private fun recoverableRecord(uploadId: String): Record? {
        val record = records[uploadId] ?: return null
        if (record.completed && isCompletedRecordReadable(record)) return record
        val uri = Uri.parse(record.uri)
        return when (rowState(uri)) {
            RowState.ABSENT -> {
                records.remove(uploadId)
                persist()
                null
            }
            RowState.PUBLISHED -> {
                if (!record.completed && record.publicationAttempted &&
                    stagedBytesVerified(record, uri)
                ) {
                    markCompleted(record)
                } else {
                    error("Upload completato temporaneamente non disponibile")
                }
            }
            RowState.PENDING -> {
                if (record.completed) error("Upload completato temporaneamente non disponibile")
                record
            }
            RowState.UNKNOWN -> error("Stato upload temporaneamente non disponibile")
        }
    }

    @Synchronized
    fun writeChunk(
        uploadId: String,
        requestedName: String,
        mimeType: String?,
        totalBytes: Long,
        offset: Long,
        input: InputStream,
        contentLength: Long,
        expectedSha256: String?
    ): ResumableUploadStatus {
        require(
            TransferReliabilityPolicy
                .isValidUploadId(
                    uploadId
                )
        ) {
            "Upload id non valido"
        }
        require(
            TransferReliabilityPolicy
                .isValidChunk(
                    totalBytes =
                        totalBytes,
                    offset =
                        offset,
                    contentLength =
                        contentLength
                )
        ) {
            "Chunk non valido"
        }

        val existing = recoverableRecord(uploadId)
        if (existing == null && offset != 0L) {
            // A stale direct retry cannot create a new empty partial or seek
            // over bytes the receiver no longer has. The existing protocol
            // tells the browser to query authoritative status and resend.
            error("OFFSET_MISMATCH:0")
        }

        val current = existing ?: createRecord(
            uploadId = uploadId,
            requestedName = requestedName,
            mimeType = mimeType,
            totalBytes = totalBytes,
            expectedSha256 = expectedSha256
        )

        if (current.completed) {
            return current.toStatus()
        }

        if (current.totalBytes != totalBytes) {
            error("Metadati upload non coerenti")
        }

        if (offset != current.receivedBytes) {
            error("OFFSET_MISMATCH:" + current.receivedBytes)
        }

        val uri = Uri.parse(current.uri)

        if (current.publicationAttempted) {
            // An explicit retry may finish publication of the *same* staged
            // final chunk, never overwrite it. A status probe stays read-only
            // with respect to MediaStore publication.
            require(offset + contentLength == totalBytes) { "Chunk finale non coerente" }
            val retryHash = digestChunk(input, contentLength)
            if (retryHash != current.finalChunkSha256) error("HASH_MISMATCH")
            check(stagedBytesVerified(current, uri)) { "File parziale non verificabile" }
            return publishStaged(current, uri, newlyAttempted = false).toStatus()
        }

        val chunkDigest = if (offset + contentLength == totalBytes) {
            MessageDigest.getInstance("SHA-256")
        } else null

        val written = try {
            resolver.openFileDescriptor(uri, "rw")
                ?.use { descriptor ->
                    FileOutputStream(descriptor.fileDescriptor)
                        .channel
                        .use { channel ->
                            // The ledger offset is an acknowledged byte count, not
                            // proof that those bytes still exist in the provider.
                            // Seeking beyond a shortened file would create a zero
                            // hole and could publish corrupt data without a client hash.
                            // Allow a longer unacknowledged tail from an interrupted
                            // retry; the next chunk overwrites it at the known offset.
                            check(channel.size() >= offset) { "File parziale non verificabile" }
                            channel.position(offset)

                            val buffer = ByteArray(CHUNK_IO_BUFFER)
                            var remaining = contentLength
                            var copied = 0L

                            while (remaining > 0L) {
                                val wanted =
                                    min(
                                        remaining,
                                        buffer.size.toLong()
                                    ).toInt()

                                val read =
                                    input.read(
                                        buffer,
                                        0,
                                        wanted
                                    )

                                if (read <= 0) {
                                    error("Chunk interrotto")
                                }

                                val byteBuffer =
                                    java.nio.ByteBuffer.wrap(
                                        buffer,
                                        0,
                                        read
                                    )

                                while (
                                    byteBuffer.hasRemaining()
                                ) {
                                    channel.write(
                                        byteBuffer
                                    )
                                }

                                chunkDigest?.update(buffer, 0, read)
                                copied += read
                                remaining -= read
                            }

                            if (offset + copied == totalBytes) {
                                check(channel.size() == totalBytes) { "Dimensione finale non coerente" }
                            }
                            channel.force(false)
                            copied
                        }
                }
                ?: error("Impossibile aprire il file parziale")
        } catch (failure: Exception) {
            // The provider may remove the row after the preflight but before
            // or during the write. Never translate an ambiguous I/O failure
            // into a restart: only a confirmed missing item permits it.
            failIfMissingPartial(uploadId, uri)
            throw failure
        }

        if (written != contentLength) {
            error("Chunk incompleto")
        }

        val received = offset + written
        val updated =
            current.copy(
                receivedBytes = received,
                updatedAtMillis = System.currentTimeMillis()
            )

        if (received == totalBytes) {
            val shouldHash =
                updated.expectedSha256 != null ||
                    totalBytes <= HASH_LIMIT_BYTES

            val finalHash = try {
                if (shouldHash) sha256(uri) else null
            } catch (failure: Exception) {
                failIfMissingPartial(uploadId, uri)
                throw failure
            }

            val expected =
                updated.expectedSha256
                    ?.lowercase(Locale.ROOT)
                    ?.takeIf { it.length == 64 }

            if (
                expected != null &&
                finalHash != null &&
                !MessageDigest.isEqual(
                    expected.toByteArray(),
                    finalHash.toByteArray()
                )
            ) {
                runCatching {
                    resolver.delete(
                        uri,
                        null,
                        null
                    )
                }
                records.remove(uploadId)
                persist()
                error("HASH_MISMATCH")
            }

            // Persist the pre-publication offset plus proof of staged bytes
            // before calling the external provider. If the process dies after
            // commit, the fence survives and an exact published row can be
            // reconciled without a duplicate or destructive retry.
            val staged = current.copy(
                publicationAttempted = true,
                finalChunkSha256 = checkNotNull(chunkDigest).digest().toHex(),
                finalSha256 = finalHash,
                updatedAtMillis = System.currentTimeMillis()
            )
            records[uploadId] = staged
            return publishStaged(staged, uri, newlyAttempted = true).toStatus()
        }

        records[uploadId] = updated
        persist()

        return updated.toStatus()
    }

    private fun publishStaged(
        staged: Record,
        uri: Uri,
        newlyAttempted: Boolean
    ): Record {
        // Retry also requires a durable fence: a preceding commit could have
        // failed before the provider was invoked.
        persist(durable = true)
        val published = try {
            publishOverride?.invoke(uri) ?: resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null
            )
        } catch (failure: Exception) {
            failIfMissingPartial(staged.uploadId, uri)
            throw failure
        }
        if (published != 1) {
            if (published == 0) {
                failIfMissingPartial(staged.uploadId, uri)
                // A definite zero on the initial attempt permits ordinary
                // cancellation/retry only while the exact row remains pending.
                // A previous ambiguous attempt must never lose its fence.
                if (newlyAttempted && rowState(uri) == RowState.PENDING) {
                    records[staged.uploadId] = staged.copy(
                        publicationAttempted = false,
                        finalChunkSha256 = null,
                        finalSha256 = null
                    )
                    persist(durable = true)
                }
            }
            error("Impossibile pubblicare il file parziale")
        }
        return markCompleted(staged)
    }

    // Recovery is the first time we can acknowledge a potentially older
    // publication. Refuse a stale/wrong-sized row or changed verified hash.
    private fun stagedBytesVerified(record: Record, uri: Uri): Boolean =
        runCatching {
            val tailLength = record.totalBytes - record.receivedBytes
            check(TransferReliabilityPolicy.isValidChunk(
                record.totalBytes, record.receivedBytes, tailLength
            ))
            val tailMatches = resolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                if (descriptor.statSize != record.totalBytes) return@use false
                FileInputStream(descriptor.fileDescriptor).use { input ->
                    input.channel.position(record.receivedBytes)
                    // For large files without a full digest, verify only the
                    // staged final chunk, never reread the entire prefix.
                    digestChunk(input, tailLength) == record.finalChunkSha256
                }
            } ?: false
            tailMatches &&
                (record.finalSha256 == null || sha256(uri) == record.finalSha256)
        }.getOrDefault(false)

    private fun markCompleted(staged: Record): Record {
        val completed = staged.copy(
            receivedBytes = staged.totalBytes,
            completed = true,
            publicationAttempted = false,
            finalChunkSha256 = null,
            updatedAtMillis = System.currentTimeMillis()
        )
        records[staged.uploadId] = completed
        persist()
        return completed
    }

    private fun digestChunk(input: InputStream, contentLength: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK_IO_BUFFER)
        var remaining = contentLength
        while (remaining > 0) {
            val read = input.read(buffer, 0, min(remaining, buffer.size.toLong()).toInt())
            if (read <= 0) error("Chunk interrotto")
            digest.update(buffer, 0, read)
            remaining -= read
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Synchronized
    fun cancel(uploadId: String): Boolean {
        val record =
            records[uploadId]
                ?: return false

        // A late cancel may race a committed final chunk whose ACK was lost.
        // Keep the readable receipt: retrying that file must not create a copy.
        if (record.completed) return false

        val uri = Uri.parse(record.uri)
        when (rowState(uri)) {
            RowState.ABSENT -> {
                records.remove(uploadId)
                persist()
                return true
            }
            RowState.PUBLISHED, RowState.UNKNOWN -> return false
            RowState.PENDING -> if (record.publicationAttempted) return false
        }
        when (runCatching { resolver.delete(uri, null, null) }.getOrNull()) {
            1 -> Unit
            0 -> if (!missingPartial(uri)) return false
            else -> return false
        }

        records.remove(uploadId)
        persist()
        return true
    }

    private enum class RowState { ABSENT, PENDING, PUBLISHED, UNKNOWN }

    // Exact pending-inclusive query. A null cursor, permission failure,
    // unexpected multiplicity or unknown flag is not proof of absence.
    @Suppress("DEPRECATION")
    private fun rowState(uri: Uri): RowState =
        runCatching {
            resolver.query(
                MediaStore.setIncludePending(uri),
                arrayOf(MediaStore.Downloads.IS_PENDING),
                null, null, null
            )?.use { cursor ->
                when {
                    cursor.count == 0 -> RowState.ABSENT
                    cursor.count != 1 || !cursor.moveToFirst() || cursor.isNull(0) ->
                        RowState.UNKNOWN
                    cursor.getInt(0) == 1 -> RowState.PENDING
                    cursor.getInt(0) == 0 -> RowState.PUBLISHED
                    else -> RowState.UNKNOWN
                }
            } ?: RowState.UNKNOWN
        }.getOrDefault(RowState.UNKNOWN)

    private fun missingPartial(uri: Uri): Boolean = rowState(uri) == RowState.ABSENT

    // Must run under the same store lock as the current write. Missing is
    // conclusive only when the exact pending-inclusive query returns zero.
    private fun failIfMissingPartial(uploadId: String, uri: Uri) {
        if (missingPartial(uri)) {
            records.remove(uploadId)
            persist()
            error("OFFSET_MISMATCH:0")
        }
    }

    @Synchronized
    fun cleanupOld(
        now: Long = System.currentTimeMillis()
    ) {
        val expired =
            records.values.filter {
                now - it.updatedAtMillis >
                    KEEP_METADATA_MS
            }

        var changed = false
        expired.forEach { record ->
            if (!record.completed) {
                val uri = Uri.parse(record.uri)
                when (rowState(uri)) {
                    RowState.UNKNOWN -> return@forEach
                    RowState.PENDING -> {
                        // Retain ambiguous attempts for an explicit identical
                        // final-chunk retry. The orphan sweep must skip them.
                        if (record.publicationAttempted) return@forEach
                        val deleted = runCatching { resolver.delete(uri, null, null) }.getOrNull()
                        if (deleted != 1 && !missingPartial(uri)) return@forEach
                    }
                    RowState.PUBLISHED, RowState.ABSENT -> Unit
                }
            }
            records.remove(record.uploadId)
            changed = true
        }

        if (changed) {
            persist()
        }
    }

    @Synchronized
    private fun cleanupOrphanedPending(
        now: Long = System.currentTimeMillis()
    ) {
        val activeUris =
            records.values
                .filterNot { it.completed }
                .map { it.uri }
                .toSet()

        val projection =
            arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DATE_MODIFIED
            )

        val selection =
            MediaStore.Downloads.IS_PENDING +
                "=? AND " +
                MediaStore.Downloads.RELATIVE_PATH +
                "=?"

        TransferStoragePaths
            .MANAGED_RELATIVE_PATHS
            .forEach { relativePath ->
                val args =
                    arrayOf(
                        "1",
                        relativePath
                    )

                runCatching {
                    resolver.query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        projection,
                        selection,
                        args,
                        null
                    )?.use { cursor ->
                        val idIndex =
                            cursor.getColumnIndexOrThrow(
                                MediaStore.Downloads._ID
                            )

                        val modifiedIndex =
                            cursor.getColumnIndexOrThrow(
                                MediaStore.Downloads.DATE_MODIFIED
                            )

                        while (cursor.moveToNext()) {
                            val id =
                                cursor.getLong(idIndex)

                            val uri =
                                Uri.withAppendedPath(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                    id.toString()
                                )

                            if (uri.toString() in activeUris) {
                                continue
                            }

                            val modifiedSeconds =
                                cursor.getLong(
                                    modifiedIndex
                                )

                            val modifiedMillis =
                                modifiedSeconds * 1000L

                            if (
                                now - modifiedMillis >
                                KEEP_METADATA_MS
                            ) {
                                runCatching {
                                    resolver.delete(
                                        uri,
                                        null,
                                        null
                                    )
                                }
                            }
                        }
                    }
                }
            }
    }

    private fun isCompletedRecordReadable(
        record: Record
    ): Boolean =
        runCatching {
            resolver.openAssetFileDescriptor(
                Uri.parse(record.uri),
                "r"
            )?.use {
                true
            } ?: false
        }.getOrDefault(false)

    private fun createRecord(
        uploadId: String,
        requestedName: String,
        mimeType: String?,
        totalBytes: Long,
        expectedSha256: String?
    ): Record {
        val displayName =
            uniqueDisplayName(
                FileNameUtils.sanitize(
                    requestedName
                )
            )

        val values =
            ContentValues().apply {
                put(
                    MediaStore.Downloads.DISPLAY_NAME,
                    displayName
                )
                put(
                    MediaStore.Downloads.MIME_TYPE,
                    mimeType
                        ?: "application/octet-stream"
                )
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    TransferStoragePaths.CURRENT_RELATIVE_PATH
                )
                put(
                    MediaStore.Downloads.IS_PENDING,
                    1
                )
            }

        val uri =
            resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                values
            ) ?: error(
                "Impossibile creare il file parziale"
            )

        val record =
            Record(
                uploadId = uploadId,
                displayName = displayName,
                mimeType = mimeType,
                totalBytes = totalBytes,
                receivedBytes = 0L,
                uri = uri.toString(),
                expectedSha256 =
                    expectedSha256
                        ?.lowercase(Locale.ROOT)
                        ?.takeIf {
                            it.matches(
                                Regex("[0-9a-f]{64}")
                            )
                        },
                finalSha256 = null,
                completed = false,
                updatedAtMillis =
                    System.currentTimeMillis()
            )

        records[uploadId] = record
        persist()

        return record
    }

    private fun uniqueDisplayName(
        safeName: String
    ): String {
        val dot = safeName.lastIndexOf('.')

        val base =
            if (dot > 0) {
                safeName.substring(0, dot)
            } else {
                safeName
            }

        val ext =
            if (
                dot > 0 &&
                dot < safeName.lastIndex
            ) {
                safeName.substring(dot)
            } else {
                ""
            }

        var candidate = safeName
        var suffix = 1

        while (nameExists(candidate)) {
            candidate =
                base + " (" + suffix + ")" + ext
            suffix++
        }

        return candidate
    }

    private fun nameExists(
        displayName: String
    ): Boolean {
        val projection =
            arrayOf(
                MediaStore.Downloads._ID
            )

        val selection =
            MediaStore.Downloads.DISPLAY_NAME +
                "=?"

        return resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            arrayOf(displayName),
            null
        )?.use {
            it.moveToFirst()
        } ?: false
    }

    private fun sha256(uri: Uri): String {
        val digest =
            MessageDigest.getInstance(
                "SHA-256"
            )

        resolver.openInputStream(uri)
            ?.buffered(CHUNK_IO_BUFFER)
            ?.use { input ->
                val buffer =
                    ByteArray(
                        CHUNK_IO_BUFFER
                    )

                while (true) {
                    val read =
                        input.read(buffer)

                    if (read <= 0) {
                        break
                    }

                    digest.update(
                        buffer,
                        0,
                        read
                    )
                }
            }
            ?: error(
                "Impossibile verificare il file"
            )

        return digest.digest()
            .joinToString("") {
                "%02x".format(it)
            }
    }

    private fun Record.toStatus() =
        ResumableUploadStatus(
            uploadId = uploadId,
            displayName = displayName,
            mimeType = mimeType,
            totalBytes = totalBytes,
            receivedBytes = receivedBytes,
            contentUri =
                if (completed) uri else null,
            completed = completed,
            sha256 = finalSha256
        )

    private fun load() {
        val raw =
            prefs.getString(
                KEY,
                null
            ) ?: return

        runCatching {
            val array = JSONArray(raw)

            for (
                index in
                0 until array.length()
            ) {
                val item =
                    array.getJSONObject(
                        index
                    )

                val record =
                    Record(
                        uploadId =
                            item.getString(
                                "id"
                            ),
                        displayName =
                            item.getString(
                                "name"
                            ),
                        mimeType =
                            item.optString(
                                "mime",
                                ""
                            ).takeIf {
                                it.isNotBlank()
                            },
                        totalBytes =
                            item.getLong(
                                "total"
                            ),
                        receivedBytes =
                            item.getLong(
                                "received"
                            ),
                        uri =
                            item.getString(
                                "uri"
                            ),
                        expectedSha256 =
                            item.optString(
                                "expected",
                                ""
                            ).takeIf {
                                it.isNotBlank()
                            },
                        finalSha256 =
                            item.optString(
                                "final",
                                ""
                            ).takeIf {
                                it.matches(Regex("[0-9a-f]{64}"))
                            },
                        completed =
                            item.getBoolean(
                                "completed"
                            ),
                        updatedAtMillis =
                            item.getLong(
                                "updated"
                            ),
                        publicationAttempted =
                            item.optBoolean("publicationAttempted", false),
                        finalChunkSha256 =
                            item.optString("finalChunkSha256", "").takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                    )

                records[
                    record.uploadId
                ] = record
            }
        }
    }

    private fun persist(durable: Boolean = false) {
        val array = JSONArray()

        records.values.forEach {
            record ->
            array.put(
                JSONObject().apply {
                    put(
                        "id",
                        record.uploadId
                    )
                    put(
                        "name",
                        record.displayName
                    )
                    put(
                        "mime",
                        record.mimeType
                            ?: JSONObject.NULL
                    )
                    put(
                        "total",
                        record.totalBytes
                    )
                    put(
                        "received",
                        record.receivedBytes
                    )
                    put(
                        "uri",
                        record.uri
                    )
                    put(
                        "expected",
                        record.expectedSha256
                            ?: JSONObject.NULL
                    )
                    put(
                        "final",
                        record.finalSha256
                            ?: JSONObject.NULL
                    )
                    put(
                        "completed",
                        record.completed
                    )
                    put(
                        "updated",
                        record.updatedAtMillis
                    )
                    put("publicationAttempted", record.publicationAttempted)
                    put("finalChunkSha256", record.finalChunkSha256 ?: JSONObject.NULL)
                }
            )
        }

        val edit = prefs.edit().putString(KEY, array.toString())
        if (durable) {
            check(edit.commit()) { "Impossibile salvare lo stato upload" }
        } else {
            edit.apply()
        }
    }

    companion object {
        private const val KEY =
            "uploads"

        private const val CHUNK_IO_BUFFER =
            256 * 1024

        private const val KEEP_METADATA_MS =
            24L * 60L * 60L * 1000L

        private const val HASH_LIMIT_BYTES =
            256L * 1024L * 1024L
    }
}
