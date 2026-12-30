package com.riccardopinato.inviaalpc.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.os.SystemClock
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Real HTTPS HTTP/API and MediaStore transfer on Android emulator. All
 * synthetic contents remain on 127.0.0.1 and are deleted after each test.
 * Passing does not certify Windows/phone physical network or large-file Doze.
 */
@RunWith(AndroidJUnit4::class)
class LocalTransferContentInstrumentedTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun singleUploadCommitSurvivesLateAbortAndKeepsExactBytes() {
        val store = ReceivedFileStore(context)
        val bytes = byteArrayOf(7, 42, 91)
        val d = store.create("single-commit-${UUID.randomUUID()}.bin", null)
        try {
            d.output.use { it.write(bytes) }
            store.complete(d)
            store.abort(d) // server catch after failed final ACK
            assertEquals(0, isPending(d.uri))
            assertArrayEquals(bytes, context.contentResolver.openInputStream(d.uri)!!.use { it.readBytes() })
        } finally { context.contentResolver.delete(d.uri, null, null) }
    }

    @Test
    fun singleUploadZeroRowPublicationFailsAndPendingCleanupIsSafe() {
        val store = ReceivedFileStore(context)
        val d = store.create("single-zero-${UUID.randomUUID()}.bin", null)
        try {
            d.output.use { it.write(byteArrayOf(17)) }
            assertTrue("Zero rows must not be acknowledged", runCatching { store.complete(d) { 0 } }.isFailure)
            assertEquals(1, isPending(d.uri))
            store.abort(d)
            assertTrue(isPending(d.uri) == null)
        } finally { context.contentResolver.delete(d.uri, null, null) }
    }

    @Test
    fun singleUploadAmbiguousCommittedPublicationMustNotDeleteDocument() {
        val store = ReceivedFileStore(context)
        val bytes = byteArrayOf(9, 2, 6, 5)
        val d = store.create("single-ambiguous-${UUID.randomUUID()}.bin", null)
        try {
            d.output.use { it.write(bytes) }
            val result = runCatching {
                store.complete(d) { uri ->
                    check(context.contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }, null, null) == 1)
                    throw java.io.IOException("Synthetic lost provider acknowledgement")
                }
            }
            assertTrue(result.isFailure)
            assertEquals(0, isPending(d.uri))
            store.abort(d)
            assertEquals(0, isPending(d.uri))
            assertArrayEquals(bytes, context.contentResolver.openInputStream(d.uri)!!.use { it.readBytes() })
        } finally { context.contentResolver.delete(d.uri, null, null) }
    }

    @Test
    fun singleUploadAmbiguousPendingPublicationAllowsLateCommit() {
        val store = ReceivedFileStore(context)
        val bytes = byteArrayOf(21, 8, 90)
        val d = store.create("single-late-" + UUID.randomUUID() + ".bin", null)
        try {
            d.output.use { it.write(bytes) }
            assertTrue(runCatching {
                store.complete(d) {
                    store.abort(d)
                    check(isPending(d.uri) == 1)
                    throw java.io.IOException("Synthetic provider exception before late commit")
                }
            }.isFailure)
            assertEquals(1, isPending(d.uri))
            store.abort(d)
            assertEquals(1, isPending(d.uri))
            assertTrue(runCatching { store.complete(d) { 1 } }.isFailure)
            assertEquals(1, context.contentResolver.update(d.uri, ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }, null, null))
            store.abort(d)
            assertEquals(0, isPending(d.uri))
            assertArrayEquals(bytes, context.contentResolver.openInputStream(d.uri)!!.use { it.readBytes() })
        } finally { context.contentResolver.delete(d.uri, null, null) }
    }

    @Test
    fun singleUploadUnexpectedMultipleRowsIsAmbiguousAndRetainsPending() {
        val store = ReceivedFileStore(context)
        val d = store.create("single-multiple-" + UUID.randomUUID() + ".bin", null)
        try {
            d.output.use { it.write(byteArrayOf(2, 3)) }
            assertTrue(runCatching { store.complete(d) { 2 } }.isFailure)
            store.abort(d)
            assertEquals(1, isPending(d.uri))
        } finally { context.contentResolver.delete(d.uri, null, null) }
    }

    @Test
    fun singleUploadAbortBeforePublicationRemovesOnlyOwnPendingRow() {
        val store = ReceivedFileStore(context)
        val d = store.create("single-abort-${UUID.randomUUID()}.bin", null)
        try {
            d.output.write(byteArrayOf(99))
            assertEquals(1, isPending(d.uri))
            store.abort(d)
            assertTrue(isPending(d.uri) == null)
            assertTrue(runCatching { store.complete(d) { 1 } }.isFailure)
        } finally { context.contentResolver.delete(d.uri, null, null) }
    }

    @Test
    fun resumableAmbiguousCommittedPublicationSurvivesCancelAndReload() {
        val id = "resume-commit-" + UUID.randomUUID()
        val bytes = byteArrayOf(21, 8, 90, 12, 49)
        val hash = sha256(bytes)
        var publishedUri: Uri? = null
        val store = ResumableUploadStore(context) { uri ->
            publishedUri = uri
            check(publishPending(uri) == 1)
            throw java.io.IOException("Synthetic lost resumable provider acknowledgement")
        }
        try {
            val prefix = bytes.copyOfRange(0, 2)
            val tail = bytes.copyOfRange(2, bytes.size)
            assertEquals(2L, writeResume(store, id, bytes.size, 0, prefix, hash).receivedBytes)
            assertTrue(runCatching { writeResume(store, id, bytes.size, 2, tail, hash) }.isFailure)
            val uri = requireNotNull(publishedUri)
            assertEquals(0, isPending(uri))
            assertTrue("Late cancel must preserve committed file", !store.cancel(id))

            // New store reads the durable pre-publication receipt.
            val recreated = ResumableUploadStore(context)
            val status = requireNotNull(recreated.status(id))
            assertTrue(status.completed)
            assertEquals(bytes.size.toLong(), status.receivedBytes)
            assertEquals(uri.toString(), status.contentUri)
            assertEquals(hash, status.sha256)
            assertTrue(!recreated.cancel(id))
            val retry = writeResume(recreated, id, bytes.size, 2, tail, hash)
            assertEquals(uri.toString(), retry.contentUri)
            assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        } finally {
            publishedUri?.let { context.contentResolver.delete(it, null, null) }
            runCatching { ResumableUploadStore(context).status(id) }
        }
    }

    @Test
    fun resumableAmbiguousPendingPublicationAllowsIdenticalRetryWithoutRewrite() {
        val id = "resume-pending-" + UUID.randomUUID()
        val bytes = byteArrayOf(7, 42, 91, 13)
        val hash = sha256(bytes)
        var pendingUri: Uri? = null
        val store = ResumableUploadStore(context) { uri ->
            pendingUri = uri
            check(isPending(uri) == 1)
            throw java.io.IOException("Synthetic ambiguous pending publication")
        }
        try {
            val prefix = bytes.copyOfRange(0, 2)
            val tail = bytes.copyOfRange(2, bytes.size)
            writeResume(store, id, bytes.size, 0, prefix, hash)
            assertTrue(runCatching { writeResume(store, id, bytes.size, 2, tail, hash) }.isFailure)
            val uri = requireNotNull(pendingUri)
            assertTrue(!store.cancel(id))
            assertEquals(1, isPending(uri))

            val recreated = ResumableUploadStore(context)
            val status = requireNotNull(recreated.status(id))
            assertTrue(!status.completed)
            assertEquals(2L, status.receivedBytes)
            assertTrue("Uncertain publication stays fenced after reload", !recreated.cancel(id))
            assertTrue(runCatching {
                writeResume(recreated, id, bytes.size, 2, byteArrayOf(1, 2), hash)
            }.exceptionOrNull()?.message == "HASH_MISMATCH")
            assertEquals(1, isPending(uri))
            val retry = writeResume(recreated, id, bytes.size, 2, tail, hash)
            assertTrue(retry.completed)
            assertEquals(uri.toString(), retry.contentUri)
            assertEquals(hash, retry.sha256)
            assertEquals(0, isPending(uri))
            assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        } finally {
            pendingUri?.let { context.contentResolver.delete(it, null, null) }
            runCatching { ResumableUploadStore(context).status(id) }
        }
    }

    @Test
    fun resumableConfirmedZeroPublicationStillAllowsOrdinaryCancel() {
        val id = "resume-zero-" + UUID.randomUUID()
        val bytes = byteArrayOf(11, 12)
        var pendingUri: Uri? = null
        val store = ResumableUploadStore(context) { uri ->
            pendingUri = uri
            0
        }
        try {
            assertTrue(runCatching { writeResume(store, id, bytes.size, 0, bytes, sha256(bytes)) }.isFailure)
            val uri = requireNotNull(pendingUri)
            assertEquals(1, isPending(uri))
            assertTrue(store.cancel(id))
            assertTrue(isPending(uri) == null)
            assertTrue(store.status(id) == null)
        } finally {
            pendingUri?.let { context.contentResolver.delete(it, null, null) }
        }
    }

    @Test
    fun resumableLargePendingAlteredTailCannotBePublished() {
        assertLargeAmbiguousTailRejected(published = false)
    }

    @Test
    fun resumableLargePublishedAlteredTailCannotBeAcknowledged() {
        assertLargeAmbiguousTailRejected(published = true)
    }

    private fun assertLargeAmbiguousTailRejected(published: Boolean) {
        val id = "resume-large-" + UUID.randomUUID()
        val offset = 256L * 1024 * 1024
        val tail = byteArrayOf(21, 8, 90)
        val total = offset + tail.size
        val resolver = context.contentResolver
        var fixtureUri: Uri? = null
        fun write(store: ResumableUploadStore, off: Long, bytes: ByteArray) =
            store.writeChunk(id, "$id.bin", "application/octet-stream", total, off,
                bytes.inputStream(), bytes.size.toLong(), null)
        try {
            // Obtain the real pending MediaStore row through the production
            // store, then sparse-seed its already received prefix so this
            // regression needs neither a 256 MiB allocation nor a full read.
            write(ResumableUploadStore(context), 0L, byteArrayOf(1))
            val prefs = context.getSharedPreferences("resumable_uploads", Context.MODE_PRIVATE)
            val records = JSONArray(prefs.getString("uploads", "[]"))
            val entry = (0 until records.length())
                .map { records.getJSONObject(it) }
                .single { it.getString("id") == id }
            val uri = Uri.parse(entry.getString("uri"))
            fixtureUri = uri
            fun writeAt(position: Long, byte: Byte) {
                val fd = requireNotNull(resolver.openFileDescriptor(uri, "rw"))
                fd.use {
                    java.io.FileOutputStream(it.fileDescriptor).use { output ->
                        output.channel.position(position)
                        output.write(byte.toInt())
                    }
                }
            }
            writeAt(offset - 1L, 0)
            entry.put("received", offset)
            assertTrue(prefs.edit().putString("uploads", records.toString()).commit())
            val first = ResumableUploadStore(context) {
                if (published) check(publishPending(it) == 1)
                throw java.io.IOException("Synthetic ambiguous large-file publication")
            }
            assertTrue(runCatching { write(first, offset, tail) }.isFailure)
            assertEquals(total, resolver.openFileDescriptor(uri, "r")!!.use { it.statSize })
            writeAt(offset + 1L, 99)
            val recreated = ResumableUploadStore(context)
            assertTrue(!recreated.cancel(id))
            if (published) {
                assertTrue(runCatching { recreated.status(id) }.isFailure)
            } else {
                assertTrue(runCatching { write(recreated, offset, tail) }.isFailure)
            }
            assertEquals(if (published) 0 else 1, isPending(uri))
            assertEquals(total, resolver.openFileDescriptor(uri, "r")!!.use { it.statSize })
            resolver.openFileDescriptor(uri, "r")!!.use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).use { input ->
                    input.channel.position(offset + 1L)
                    assertEquals(99, input.read())
                }
            }
        } finally {
            fixtureUri?.let { resolver.delete(it, null, null) }
            runCatching { ResumableUploadStore(context).status(id) }
        }
    }

    @Test
    fun resumableShortenedAcknowledgedPrefixCannotBePublishedButLongerTailCanRetry() {
        val resolver = context.contentResolver
        val prefix = byteArrayOf(11, 22, 33, 44)
        val suffix = byteArrayOf(55, 66, 77, 88)
        val whole = prefix + suffix
        val prefs = context.getSharedPreferences("resumable_uploads", Context.MODE_PRIVATE)

        for (shortened in listOf(true, false)) {
            val id = "resume-prefix-" + UUID.randomUUID()
            var fixtureUri: Uri? = null
            var publicationCalls = 0
            val store = ResumableUploadStore(context, false) { uri ->
                publicationCalls++
                publishPending(uri)
            }
            fun write(offset: Long, bytes: ByteArray) = store.writeChunk(
                id, "$id.bin", "application/octet-stream", whole.size.toLong(),
                offset, bytes.inputStream(), bytes.size.toLong(), null
            )
            try {
                assertEquals(prefix.size.toLong(), write(0L, prefix).receivedBytes)
                val records = JSONArray(prefs.getString("uploads", "[]"))
                val entry = (0 until records.length())
                    .map { records.getJSONObject(it) }
                    .single { it.getString("id") == id }
                val uri = Uri.parse(entry.getString("uri"))
                fixtureUri = uri
                assertEquals(1, isPending(uri))

                // Change only this synthetic row. The persisted offset stays
                // acknowledged; without a client SHA the final length cannot
                // distinguish a hole from the original prefix.
                requireNotNull(resolver.openFileDescriptor(uri, "rw")).use { descriptor ->
                    java.io.FileOutputStream(descriptor.fileDescriptor).use { output ->
                        if (shortened) {
                            output.channel.truncate(2L)
                        } else {
                            output.channel.position(prefix.size.toLong())
                            output.write(byteArrayOf(99, 98))
                        }
                        output.channel.force(false)
                    }
                }
                val expectedSize = if (shortened) 2L else prefix.size.toLong() + 2L
                assertEquals(expectedSize, requireNotNull(resolver.openFileDescriptor(uri, "r")).use { it.statSize })

                if (shortened) {
                    val failure = runCatching { write(prefix.size.toLong(), suffix) }.exceptionOrNull()
                    assertEquals("File parziale non verificabile", failure?.message)
                    assertEquals(0, publicationCalls)
                    assertEquals(1, isPending(uri))
                    assertEquals(prefix.size.toLong(), requireNotNull(store.status(id)).receivedBytes)
                    assertArrayEquals(prefix.copyOf(2), requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
                } else {
                    val receipt = write(prefix.size.toLong(), suffix)
                    assertTrue(receipt.completed)
                    assertEquals(1, publicationCalls)
                    assertEquals(0, isPending(uri))
                    assertEquals(whole.size.toLong(), receipt.receivedBytes)
                    assertArrayEquals(whole, requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() })
                }
            } finally {
                // Remove only this random, test-owned row and reconcile its
                // own ledger entry. Never clear shared upload metadata.
                fixtureUri?.let { resolver.delete(it, null, null) }
                runCatching { store.status(id) }
            }
        }
    }

    private fun publishPending(uri: Uri): Int =
        context.contentResolver.update(uri, ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 0)
        }, null, null)

    private fun writeResume(
        store: ResumableUploadStore,
        id: String,
        total: Int,
        offset: Int,
        chunk: ByteArray,
        hash: String
    ): ResumableUploadStatus = store.writeChunk(
        id, "$id.bin", "application/octet-stream", total.toLong(), offset.toLong(),
        chunk.inputStream(), chunk.size.toLong(), hash
    )

    @Suppress("DEPRECATION")
    private fun isPending(uri: Uri): Int? =
        requireNotNull(context.contentResolver.query(MediaStore.setIncludePending(uri),
            arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null
        )).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }

    @Test
    fun phoneToBrowserDownloadIsByteExactAndSupportsRange() {
        TransferRuntime.initialize(context)
        val data = ByteArray(4096) { i -> ((i * 97 + 13) and 255).toByte() }
        val uri = makeMediaStoreFile(data)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        try {
            val item = SharedItem(
                id = "qa-source", uri = uri, displayName = "qA-Ünicode.bin",
                mimeType = "application/octet-stream", sizeBytes = data.size.toLong()
            )
            val session = manager.create(
                "127.0.0.1", port, server.certificateFingerprintSha256,
                listOf(item), null, null
            )
            val sid = authenticate(port, session)
            val full = request(port, session.tlsFingerprintSha256, "GET",
                "/download/${session.token}/${item.id}", sid)
            assertEquals(200, full.code)
            assertArrayEquals(data, full.body)
            val partial = request(port, session.tlsFingerprintSha256, "GET",
                "/download/${session.token}/${item.id}", sid,
                mapOf("Range" to "bytes=100-299"))
            assertEquals(206, partial.code)
            assertArrayEquals(data.copyOfRange(100, 300), partial.body)
            assertEquals("bytes 100-299/4096", partial.headers["content-range"])
            val invalid = request(port, session.tlsFingerprintSha256, "GET",
                "/download/${session.token}/${item.id}", sid,
                mapOf("Range" to "bytes=9999-10000"))
            assertEquals(416, invalid.code)
            assertTrue(manager.history.value.any {
                it.direction == TransferDirection.PHONE_TO_PC &&
                    it.fileName == item.displayName
            })
        } finally {
            server.stop()
            context.contentResolver.delete(uri, null, null)
        }
    }

    @Test
    fun phoneDownloadTailNeverCompletesButWhole200And206Do() {
        TransferRuntime.initialize(context)
        val data = ByteArray(4096) { i -> ((i * 97 + 13) and 255).toByte() }
        val uri = makeMediaStoreFile(data)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        try {
            val item = SharedItem(
                id = "qa-source", uri = uri, displayName = "range-${UUID.randomUUID()}.bin",
                mimeType = "application/octet-stream", sizeBytes = data.size.toLong()
            )
            val session = manager.create(
                "127.0.0.1", port, server.certificateFingerprintSha256,
                listOf(item), null, null
            )
            val sid = authenticate(port, session)
            fun historyCount() = manager.history.value.count { it.sessionId == session.id }
            repeat(2) {
                val tail = rawDownload(port, session, item, sid, "bytes=4095-4095")
                assertEquals(206, tail.code)
                assertEquals("bytes 4095-4095/4096", tail.headers["content-range"])
                assertArrayEquals(data.copyOfRange(4095, 4096), tail.body)
                assertEquals(0, historyCount())
                assertEquals(0, manager.operationSummary.value!!.completedFiles)
                assertEquals(0L, manager.operationSummary.value!!.completedBytes)
            }
            val prefix = rawDownload(port, session, item, sid, "bytes=0-99")
            assertEquals(206, prefix.code)
            assertArrayEquals(data.copyOfRange(0, 100), prefix.body)
            assertEquals(0, historyCount())

            val whole206 = rawDownload(port, session, item, sid, "bytes=0-4095")
            assertEquals(206, whole206.code)
            assertEquals("bytes 0-4095/4096", whole206.headers["content-range"])
            assertArrayEquals(data, whole206.body)
            assertEquals(1, historyCount())
            assertEquals(1, manager.operationSummary.value!!.completedFiles)
            assertEquals(4096L, manager.operationSummary.value!!.completedBytes)

            val full200 = rawDownload(port, session, item, sid)
            assertEquals(200, full200.code)
            assertArrayEquals(data, full200.body)
            assertEquals(2, historyCount())
            assertEquals(2, manager.operationSummary.value!!.completedFiles)
            assertEquals(8192L, manager.operationSummary.value!!.completedBytes)
        } finally {
            server.stop()
            context.contentResolver.delete(uri, null, null)
        }
    }

    @Test
    fun shortPhoneDownloadDoesNotAppendAnHttpErrorOrRecordCompletion() {
        TransferRuntime.initialize(context)
        val data = byteArrayOf(21, 8, 90, 12, 49)
        val uri = makeMediaStoreFile(data)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        try {
            // The provider file is shorter than its captured selection length.
            // Read until real TLS EOF, not an HTTP Content-Length wrapper.
            val item = SharedItem(
                id = "qa-short", uri = uri, displayName = "short-${UUID.randomUUID()}.bin",
                mimeType = "application/octet-stream", sizeBytes = 100L
            )
            val session = manager.create(
                "127.0.0.1", port, server.certificateFingerprintSha256,
                listOf(item), null, null
            )
            val sid = authenticate(port, session)
            val short = rawDownload(port, session, item, sid)
            assertEquals(200, short.code)
            assertEquals("100", short.headers["content-length"])
            assertArrayEquals(data, short.body)
            assertTrue(manager.history.value.none { it.sessionId == session.id })
            assertEquals(0, manager.operationSummary.value!!.completedFiles)
            assertEquals(0L, manager.operationSummary.value!!.completedBytes)
            assertEquals(TransferStatus.CONNECTED, manager.session.value!!.status)
        } finally {
            server.stop()
            context.contentResolver.delete(uri, null, null)
        }
    }

    @Test
    fun browserToPhoneResumesAfterOffsetConflictAndChecksSha256() {
        TransferRuntime.initialize(context)
        val bytes = ByteArray(4096) { i -> ((i * 41 + 7) and 255).toByte() }
        val digest = sha256(bytes)
        val uploadId = UUID.randomUUID().toString()
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        var savedUri: Uri? = null
        try {
            val session = manager.create(
                "127.0.0.1", port, server.certificateFingerprintSha256,
                emptyList(), null, null
            )
            val sid = authenticate(port, session)
            val target = "/upload/chunk/${session.token}"
            fun upload(offset: Int, chunk: ByteArray): Response = request(
                port, session.tlsFingerprintSha256, "POST", target,
                sid, mapOf(
                    "X-Upload-Id" to uploadId,
                    "X-File-Size" to bytes.size.toString(),
                    "X-Chunk-Offset" to offset.toString(),
                    "X-File-Name" to URLEncoder.encode("resumed-${uploadId}.bin", "UTF-8"),
                    "X-File-Type" to "application/octet-stream",
                    "X-File-Sha256" to digest
                ), chunk
            )
            val first = upload(0, bytes.copyOfRange(0, 1234))
            assertEquals(200, first.code)
            assertEquals(1234L, JSONObject(String(first.body)).getLong("received"))
            val wrong = upload(0, bytes.copyOfRange(0, 100))
            assertEquals(409, wrong.code)
            assertEquals(1234L, JSONObject(String(wrong.body)).getLong("received"))
            val status = request(port, session.tlsFingerprintSha256, "GET",
                "/upload/status/${session.token}/$uploadId", sid)
            assertEquals(200, status.code)
            assertEquals(1234L, JSONObject(String(status.body)).getLong("received"))
            val finished = upload(1234, bytes.copyOfRange(1234, bytes.size))
            assertEquals(200, finished.code)
            val finishedJson = JSONObject(String(finished.body))
            assertTrue(finishedJson.getBoolean("completed"))
            assertEquals(digest, finishedJson.getString("sha256"))
            val entry = manager.history.value.firstOrNull {
                it.fileName == "resumed-${uploadId}.bin" &&
                    it.direction == TransferDirection.PC_TO_PHONE
            }
            assertNotNull("Completed file not written to transfer history", entry)
            savedUri = Uri.parse(entry!!.contentUri)
            val received = context.contentResolver.openInputStream(savedUri!!)!!
                .use { it.readBytes() }
            assertArrayEquals(bytes, received)
            // A cancel crossing a lost final ACK cannot discard the committed
            // receipt. Otherwise the next attempt creates a duplicate file.
            fun cancel(id: String): Boolean {
                val result = request(
                    port, session.tlsFingerprintSha256, "POST",
                    "/upload/cancel/${session.token}", sid,
                    mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                    "uploadId=$id".toByteArray()
                )
                assertEquals(200, result.code)
                return JSONObject(String(result.body)).getBoolean("ok")
            }
            assertTrue("A completed upload is not cancellable", !cancel(uploadId))
            val recovered = request(port, session.tlsFingerprintSha256, "GET",
                "/upload/status/${session.token}/$uploadId", sid)
            assertEquals(200, recovered.code)
            assertEquals(finishedJson.getString("sha256"),
                JSONObject(String(recovered.body)).getString("sha256"))
            // A retry after final ACK must not create another history entry.
            assertEquals(200, upload(1234, bytes.copyOfRange(1234, bytes.size)).code)
            assertEquals(1, manager.history.value.count {
                it.fileName == "resumed-${uploadId}.bin"
            })

            fun startPartial(partialId: String): Response = request(
                port, session.tlsFingerprintSha256, "POST", target, sid,
                mapOf(
                    "X-Upload-Id" to partialId,
                    "X-File-Size" to bytes.size.toString(),
                    "X-Chunk-Offset" to "0",
                    "X-File-Name" to "partial-$partialId.bin"
                ), bytes.copyOfRange(0, 512)
            )
            val partialId = UUID.randomUUID().toString()
            assertEquals(200, startPartial(partialId).code)
            assertTrue(cancel(partialId))
            val removed = request(port, session.tlsFingerprintSha256, "GET",
                "/upload/status/${session.token}/$partialId", sid)
            assertEquals(404, removed.code)
            assertEquals("upload_not_found", JSONObject(String(removed.body)).getString("error"))

            // Simulate provider eviction of this test's own non-public row.
            // A second delete returns zero, not proof that the partial exists.
            val evictedId = UUID.randomUUID().toString()
            assertEquals(200, startPartial(evictedId).code)
            val prefs = context.getSharedPreferences("resumable_uploads", Context.MODE_PRIVATE)
            val records = JSONArray(requireNotNull(prefs.getString("uploads", null)))
            val pending = (0 until records.length()).map { records.getJSONObject(it) }
                .single { it.getString("id") == evictedId }
            assertTrue(!pending.getBoolean("completed"))
            val pendingUri = Uri.parse(pending.getString("uri"))
            assertEquals(1, context.contentResolver.delete(pendingUri, null, null))
            assertTrue("An absent partial must not leave a stale offset", cancel(evictedId))
            val missing = request(port, session.tlsFingerprintSha256, "GET",
                "/upload/status/${session.token}/$evictedId", sid)
            assertEquals(404, missing.code)
            assertEquals(0L, JSONObject(String(missing.body)).getLong("received"))
        } finally {
            server.stop()
            savedUri?.let { context.contentResolver.delete(it, null, null) }
        }
    }

    @Test
    fun replacementListenersShareResumableOffsetsAndPublicationReceipts() {
        TransferRuntime.initialize(context)
        val oldManager = TransferSessionManager(context)
        val newManager = TransferSessionManager(context)
        // Construct both listeners before either upload. This deterministically
        // represents overlapping listener generations: the old implementation
        // held separate snapshots even though both persisted the same key.
        val oldServer = LocalTransferServer(context, oldManager)
        val newServer = LocalTransferServer(context, newManager)
        val idA = UUID.randomUUID().toString()
        val idB = UUID.randomUUID().toString()
        val bytesA = byteArrayOf(11, 12, 13, 14)
        val bytesB = byteArrayOf(31, 32, 33, 34)
        val fixtures = mutableSetOf<Uri>()
        val prefs = context.getSharedPreferences("resumable_uploads", Context.MODE_PRIVATE)

        fun stored(id: String): JSONObject? {
            val records = JSONArray(prefs.getString("uploads", "[]"))
            return (0 until records.length()).map { records.getJSONObject(it) }
                .singleOrNull { it.getString("id") == id }
        }

        fun remember(id: String): Uri =
            Uri.parse(requireNotNull(stored(id)).getString("uri")).also { fixtures.add(it) }

        fun upload(session: TransferSession, sid: String, id: String,
                   data: ByteArray, offset: Int, chunk: ByteArray): Response = request(
            session.port, session.tlsFingerprintSha256, "POST",
            "/upload/chunk/${session.token}", sid, mapOf(
                "X-Upload-Id" to id,
                "X-File-Size" to data.size.toString(),
                "X-Chunk-Offset" to offset.toString(),
                "X-File-Name" to "listener-$id.bin",
                "X-File-Type" to "application/octet-stream",
                "X-File-Sha256" to sha256(data)
            ), chunk
        )

        fun status(session: TransferSession, sid: String, id: String): Response = request(
            session.port, session.tlsFingerprintSha256, "GET",
            "/upload/status/${session.token}/$id", sid
        )

        fun expectOffset(response: Response, count: Long, completed: Boolean) {
            assertEquals(200, response.code)
            val json = JSONObject(String(response.body))
            assertEquals(count, json.getLong("received"))
            assertEquals(completed, json.getBoolean("completed"))
        }

        try {
            val oldPort = oldServer.start("127.0.0.1")
            val oldSession = oldManager.create(
                "127.0.0.1", oldPort, oldServer.certificateFingerprintSha256,
                emptyList(), null, null
            )
            val oldSid = authenticate(oldPort, oldSession)

            val newPort = newServer.start("127.0.0.1")
            val newSession = newManager.create(
                "127.0.0.1", newPort, newServer.certificateFingerprintSha256,
                emptyList(), null, null
            )
            val newSid = authenticate(newPort, newSession)

            val first = upload(oldSession, oldSid, idA, bytesA, 0, bytesA.copyOfRange(0, 2))
            val uriA = remember(idA)
            expectOffset(first, 2, false)
            val second = upload(newSession, newSid, idB, bytesB, 0, bytesB.copyOfRange(0, 2))
            val uriB = remember(idB)
            expectOffset(second, 2, false)

            // Baseline red: B persists a snapshot that omits A. Both IDs must
            // remain in the durable ledger and visible through either listener.
            assertEquals(uriA.toString(), stored(idA)?.getString("uri"))
            assertEquals(uriB.toString(), stored(idB)?.getString("uri"))
            expectOffset(status(newSession, newSid, idA), 2, false)
            expectOffset(status(oldSession, oldSid, idB), 2, false)

            expectOffset(upload(newSession, newSid, idA, bytesA, 2, bytesA.copyOfRange(2, 4)), 4, true)
            expectOffset(upload(oldSession, oldSid, idB, bytesB, 2, bytesB.copyOfRange(2, 4)), 4, true)

            // Replay the final chunk via the other listener: publication must
            // keep the exact row identity, hash and bytes, never allocate again.
            expectOffset(upload(oldSession, oldSid, idA, bytesA, 2, bytesA.copyOfRange(2, 4)), 4, true)
            expectOffset(upload(newSession, newSid, idB, bytesB, 2, bytesB.copyOfRange(2, 4)), 4, true)
            assertEquals(uriA, remember(idA))
            assertEquals(uriB, remember(idB))
            assertEquals(0, isPending(uriA))
            assertEquals(0, isPending(uriB))
            assertEquals(sha256(bytesA), stored(idA)?.getString("final"))
            assertEquals(sha256(bytesB), stored(idB)?.getString("final"))
            assertArrayEquals(bytesA, context.contentResolver.openInputStream(uriA)!!.use { it.readBytes() })
            assertArrayEquals(bytesB, context.contentResolver.openInputStream(uriB)!!.use { it.readBytes() })
        } finally {
            oldServer.stop()
            newServer.stop()
            // Only exact per-test URIs obtained from the synthetic records.
            fixtures.forEach { context.contentResolver.delete(it, null, null) }
            val ledger = TransferRuntime.resumableUploadStore()
            // Reconcile those two unique IDs in the shared runtime ledger.
            // No direct store construction or global preference clearing.
            runCatching { ledger.status(idA) }
            runCatching { ledger.status(idB) }
            oldManager.destroy()
            newManager.destroy()
        }
    }

    @Test
    fun replacementListenerAcceptsNonResumableRoutesWhileOldLedgerIsStalled() {
        TransferRuntime.initialize(context)
        val oldManager = TransferSessionManager(context)
        val newManager = TransferSessionManager(context)
        val oldServer = LocalTransferServer(context, oldManager)
        val newServer = LocalTransferServer(context, newManager)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        var holder: Thread? = null

        try {
            val oldPort = oldServer.start("127.0.0.1")
            val oldSession = oldManager.create(
                "127.0.0.1", oldPort, oldServer.certificateFingerprintSha256,
                emptyList(), null, null
            )
            val oldSid = authenticate(oldPort, oldSession)
            // Ensure the old listener's ledger maintenance finished first.
            val absentId = UUID.randomUUID().toString()
            assertEquals(404, request(oldPort, oldSession.tlsFingerprintSha256, "GET",
                "/upload/status/${oldSession.token}/$absentId", oldSid).code)

            val ledger = TransferRuntime.resumableUploadStore()
            // Deterministically model an old blocking provider operation by
            // reserving the real resumable ledger monitor, without touching
            // MediaStore or shared preference metadata in this test.
            holder = Thread {
                try {
                    synchronized(ledger) {
                        entered.countDown()
                        check(release.await(30, TimeUnit.SECONDS)) { "Test ledger reservation timed out" }
                    }
                } catch (error: Throwable) {
                    holderFailure.set(error)
                }
            }.also { it.start() }
            assertTrue("Old ledger reservation not acquired", entered.await(5, TimeUnit.SECONDS))
            oldServer.stop()

            val newPort = newServer.start("127.0.0.1")
            val newSession = newManager.create(
                "127.0.0.1", newPort, newServer.certificateFingerprintSha256,
                emptyList(), null, null
            )
            // R1 would time out on quick-auth because its accept loop waited
            // for cleanup. Neither authentication nor dashboard needs ledger.
            val newSid = authenticate(newPort, newSession)
            val dashboard = request(newPort, newSession.tlsFingerprintSha256, "GET",
                "/s/${newSession.token}", newSid)
            assertEquals(200, dashboard.code)
            assertTrue("Reservation released too early", holder?.isAlive == true)
        } finally {
            // Retire while the asynchronous maintenance is still waiting;
            // it must check listener identity inside the acquired monitor.
            newServer.stop()
            oldServer.stop()
            release.countDown()
            holder?.join(5_000)
            oldManager.destroy()
            newManager.destroy()
        }
        assertTrue("Reservation thread did not terminate", holder?.isAlive != true)
        assertTrue("Reservation thread failed: " + holderFailure.get(), holderFailure.get() == null)
    }

    @Test
    fun browserToPhoneRecoversWhenProviderEvictsPendingItem() {
        TransferRuntime.initialize(context)
        val bytes = ByteArray(4096) { i -> ((i * 43 + 11) and 255).toByte() }
        val digest = sha256(bytes)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        val createdIds = mutableListOf<String>()
        val prefs = context.getSharedPreferences("resumable_uploads", Context.MODE_PRIVATE)

        fun stored(id: String): JSONObject? {
            val records = JSONArray(requireNotNull(prefs.getString("uploads", "[]")))
            return (0 until records.length()).map { records.getJSONObject(it) }
                .singleOrNull { it.getString("id") == id }
        }

        try {
            val session = manager.create(
                "127.0.0.1", port, server.certificateFingerprintSha256,
                emptyList(), null, null
            )
            val sid = authenticate(port, session)
            val target = "/upload/chunk/${session.token}"
            fun upload(id: String, offset: Int, chunk: ByteArray): Response = request(
                port, session.tlsFingerprintSha256, "POST", target, sid,
                mapOf(
                    "X-Upload-Id" to id,
                    "X-File-Size" to bytes.size.toString(),
                    "X-Chunk-Offset" to offset.toString(),
                    "X-File-Name" to "evicted-$id.bin",
                    "X-File-Type" to "application/octet-stream",
                    "X-File-Sha256" to digest
                ), chunk
            )
            fun status(id: String): Response = request(
                port, session.tlsFingerprintSha256, "GET",
                "/upload/status/${session.token}/$id", sid
            )
            fun assertMissing(id: String) {
                val result = status(id)
                assertEquals(404, result.code)
                val json = JSONObject(String(result.body))
                assertEquals("upload_not_found", json.getString("error"))
                assertEquals(0L, json.getLong("received"))
                assertTrue(stored(id) == null)
            }

            // A nonzero offset for an unknown upload must not allocate storage.
            val unknown = UUID.randomUUID().toString().also { createdIds.add(it) }
            val unknownRetry = upload(unknown, 512, bytes.copyOfRange(512, 1024))
            assertEquals(409, unknownRetry.code)
            assertEquals(0L, JSONObject(String(unknownRetry.body)).getLong("received"))
            assertMissing(unknown)

            for (directRetry in listOf(false, true)) {
                val id = UUID.randomUUID().toString().also { createdIds.add(it) }
                val first = upload(id, 0, bytes.copyOfRange(0, 512))
                assertEquals(200, first.code)
                assertEquals(512L, JSONObject(String(first.body)).getLong("received"))
                val pending = requireNotNull(stored(id))
                assertTrue(!pending.getBoolean("completed"))
                val pendingUri = Uri.parse(pending.getString("uri"))
                // Evict only the synthetic pending item owned by this test.
                assertEquals(1, context.contentResolver.delete(pendingUri, null, null))

                if (directRetry) {
                    // Simulate a browser that sends its stale offset before
                    // checking status after interruption.
                    val stale = upload(id, 512, bytes.copyOfRange(512, 1024))
                    assertEquals(409, stale.code)
                    assertEquals(0L, JSONObject(String(stale.body)).getLong("received"))
                    assertTrue(stored(id) == null)
                }
                // A fresh browser status can now safely restart from byte zero.
                assertMissing(id)
                val finished = upload(id, 0, bytes)
                assertEquals(200, finished.code)
                val result = JSONObject(String(finished.body))
                assertTrue(result.getBoolean("completed"))
                assertEquals(bytes.size.toLong(), result.getLong("received"))
                assertEquals(digest, result.getString("sha256"))
                val savedUri = Uri.parse(requireNotNull(stored(id)).getString("uri"))
                val actual = context.contentResolver.openInputStream(savedUri)!!.use { it.readBytes() }
                assertArrayEquals(bytes, actual)
                // A duplicate retry of the completed ID still returns the
                // receipt; it cannot create a second completed history entry.
                assertEquals(200, upload(id, 0, bytes).code)
                assertEquals(1, manager.history.value.count {
                    it.fileName == "evicted-$id.bin" && it.direction == TransferDirection.PC_TO_PHONE
                })
                // A completed receipt remains idempotent while readable,
                // but an explicitly absent synthetic completed item is no
                // longer advertised as available.
                assertEquals(1, context.contentResolver.delete(savedUri, null, null))
                assertMissing(id)
            }
        } finally {
            server.stop()
            // Never scan/delete other downloads; only exact fixture IDs.
            createdIds.forEach { id ->
                stored(id)?.let { record ->
                    context.contentResolver.delete(Uri.parse(record.getString("uri")), null, null)
                }
            }
        }
    }

    @Test
    fun browserToPhoneRejectsBadHashAndInvalidLink() {
        TransferRuntime.initialize(context)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        try {
            val session = manager.create(
                "127.0.0.1", port, server.certificateFingerprintSha256,
                emptyList(), null, null
            )
            val sid = authenticate(port, session)
            val invalidLink = request(
                port, session.tlsFingerprintSha256, "POST",
                "/content/${session.token}", sid,
                mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                "type=link&value=javascript%3Aalert%281%29".toByteArray()
            )
            assertEquals(400, invalidLink.code)

            val file = "tamper".toByteArray()
            val uploadId = UUID.randomUUID().toString()
            val bad = request(
                port, session.tlsFingerprintSha256, "POST",
                "/upload/chunk/${session.token}", sid,
                mapOf(
                    "X-Upload-Id" to uploadId,
                    "X-File-Size" to file.size.toString(),
                    "X-Chunk-Offset" to "0",
                    "X-File-Name" to "integrity-$uploadId.bin",
                    "X-File-Sha256" to "0".repeat(64)
                ), file
            )
            assertEquals(409, bad.code)
            assertEquals("hash_mismatch",
                JSONObject(String(bad.body)).getString("error"))
            assertTrue(manager.history.value.none { it.fileName == "integrity-$uploadId.bin" })
            val status = request(port, session.tlsFingerprintSha256, "GET",
                "/upload/status/${session.token}/$uploadId", sid)
            assertEquals(404, status.code)
        } finally {
            server.stop()
        }
    }

    @Test
    fun browserKeepsBatchControlsAndStopsAfterTerminalIntegrityError() {
        TransferRuntime.initialize(context)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var view: WebView? = null
        try {
            val session = manager.create(
                "127.0.0.1", port, server.certificateFingerprintSha256,
                emptyList(), null, null
            )
            val sid = authenticate(port, session)
            val page = request(
                port, session.tlsFingerprintSha256, "GET", "/s/${session.token}", sid
            )
            assertEquals(200, page.code)
            val finished = CountDownLatch(1)
            instrumentation.runOnMainSync {
                view = WebView(context).apply {
                    // In this test only the app-rendered document executes. Hold the
                    // batch runner below to make the two user actions deterministic.
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.blockNetworkLoads = true
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            finished.countDown()
                        }
                    }
                    loadDataWithBaseURL(
                        "https://sendpc-fixture.invalid/",
                        String(page.body, StandardCharsets.UTF_8),
                        "text/html", "UTF-8", null
                    )
                }
            }
            assertTrue("The browser document did not load", finished.await(20, TimeUnit.SECONDS))
            val webView = requireNotNull(view)
            val scenario =
                """
                window.__batchQa = 'pending';
                window.__batchQaStage = 'initial-batch';
                (async function() {
                  // The stable identity must never use metadata as a substitute
                  // for content proof. File objects below deliberately share all metadata.
                  const sharedMeta = {lastModified: 1700000000000};
                  const sameMetaA = new File(['AAAA'], 'same.bin', sharedMeta);
                  const sameMetaB = new File(['BBBB'], 'same.bin', sharedMeta);
                  const sameMetaCopy = new File(['AAAA'], 'same.bin', sharedMeta);
                  const digestOf = async text => Array.from(new Uint8Array(
                    await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text))
                  )).map(b => b.toString(16).padStart(2, '0')).join('');
                  const shaA = await digestOf('AAAA');
                  const shaB = await digestOf('BBBB');
                  const verifiedA = await stableUploadId(sameMetaA, shaA);
                  const verifiedB = await stableUploadId(sameMetaB, shaB);
                  if (verifiedA === verifiedB ||
                      verifiedA !== await stableUploadId(sameMetaCopy, shaA) ||
                      !/^v2_sha256_[0-9a-f]{64}$/.test(verifiedA)) {
                    throw Error('verified identity is not bound to content');
                  }
                  const ephemeralA = await stableUploadId(sameMetaA, null);
                  const ephemeralB = await stableUploadId(sameMetaB, null);
                  if (ephemeralA === ephemeralB ||
                      ephemeralA !== await stableUploadId(sameMetaA, null) ||
                      ephemeralA === await stableUploadId(sameMetaCopy, null) ||
                      !/^v2_selection_[0-9a-f]{48}$/.test(ephemeralA)) {
                    throw Error('unverified identity reattached another selection');
                  }
                  const names = [];
                  const actualRunner = runUploadBatch;
                  const file = name => new File(['synthetic'], name);
                  let settleFirst;
                  runUploadBatch = files => {
                    const name = files[0].name;
                    names.push(name);
                    queue.innerHTML = '';
                    queueRow(files[0], 0, 1);
                    if (name === 'first.txt') return new Promise(resolve => { settleFirst = resolve; });
                    if (name === 'failed.txt') return Promise.reject(new Error('synthetic failure'));
                    return Promise.resolve();
                  };
                  const first = uploadFiles([file('first.txt')]);
                  await uploadFiles([file('second.txt')]);
                  if (names.join(',') !== 'first.txt' ||
                      queue.querySelector('.queueName').textContent !== 'first.txt' ||
                      queue.querySelectorAll('button').length !== 2 ||
                      !input.disabled || zone.getAttribute('aria-disabled') !== 'true' ||
                      dropHint.textContent !== I.batchActive) {
                    throw Error('active controls or batch changed');
                  }
                  settleFirst();
                  await first;
                  if (input.disabled || zone.hasAttribute('aria-disabled') ||
                      dropHint.textContent !== defaultDropHint) throw Error('did not unlock after completion');
                  try {
                    await uploadFiles([file('failed.txt')]);
                    throw Error('missing synthetic failure');
                  } catch (e) {
                    if (e.message !== 'synthetic failure') throw e;
                  }
                  if (input.disabled || zone.hasAttribute('aria-disabled')) {
                    throw Error('did not unlock after failure');
                  }
                  await uploadFiles([file('second.txt')]);
                  if (names.join(',') !== 'first.txt,failed.txt,second.txt') throw Error('retry blocked');

                  // Use the real page upload client and deterministic responses;
                  // the adjacent native HTTPS test covers the actual server rejection.
                  runUploadBatch = actualRunner;
                  window.__batchQaStage = 'omitted-batch-files';
                  const actualUpload = uploadResumable;
                  const actualRegister = registerUploadBatch;
                  const seen = [];
                  const registered = [];
                  let releaseFirst;
                  let firstInvoked;
                  const firstGate = new Promise(resolve => { releaseFirst = resolve; });
                  const firstSeen = new Promise(resolve => { firstInvoked = resolve; });
                  const many = Array.from({length:MAX_BROWSER_FILES+3},
                    (_,i)=>file('selected-'+i+'.txt'));
                  let holdFirst = true;
                  registerUploadBatch = async (id,files) => { registered.push(files.length); };
                  uploadResumable = async (f,row) => {
                    seen.push(f.name);
                    if (holdFirst) {
                      holdFirst = false;
                      firstInvoked();
                      await firstGate;
                    }
                    if (f.name === 'selected-1.txt') throw Error('synthetic failure');
                    if (f.name === 'selected-2.txt') throw Error('cancelled');
                    return {alreadyCompleted:false};
                  };
                  const warning = fmt(I.omittedLimit,3,MAX_BROWSER_FILES);
                  if (batchWarning.hidden || batchWarning.textContent ||
                      batchWarning.getAttribute('role') !== 'status' ||
                      batchWarning.getAttribute('aria-atomic') !== 'true' ||
                      getComputedStyle(batchWarning).display === 'none') {
                    throw Error('omission live region is not present before the batch');
                  }
                  try {
                    const overLimit = uploadFiles(many);
                    try {
                      await firstSeen;
                      if (batchWarning.hidden || batchWarning.textContent !== warning ||
                          queue.querySelectorAll('.queueItem').length !== MAX_BROWSER_FILES) {
                        throw Error('omitted files not clearly shown during transfer');
                      }
                      await uploadFiles([file('blocked.txt')]);
                      if (batchWarning.hidden || batchWarning.textContent !== warning ||
                          registered.join(',') !== String(MAX_BROWSER_FILES)) {
                        throw Error('blocked concurrent selection changed omission warning');
                      }
                    } finally {
                      releaseFirst();
                    }
                    await overLimit;
                    if (seen.join(',') !== many.slice(0,MAX_BROWSER_FILES).map(f=>f.name).join(',') ||
                        status.textContent !== fmt(I.summary,MAX_BROWSER_FILES-2,1,1) ||
                        batchWarning.hidden || batchWarning.textContent !== warning) {
                      throw Error('mixed results hide omitted files or counts');
                    }
                    await uploadFiles([file('retry.txt')]);
                    if (batchWarning.hidden || batchWarning.textContent ||
                        status.textContent !== fmt(I.summaryOk,1)) {
                      throw Error('new accepted selection did not clear omission warning');
                    }
                    await uploadFiles(many.slice(3).concat([file('extra-1.txt'),file('extra-2.txt')]));
                    if (batchWarning.hidden ||
                        batchWarning.textContent !== fmt(I.omittedLimit,2,MAX_BROWSER_FILES) ||
                        status.textContent !== fmt(I.summaryOk,MAX_BROWSER_FILES)) {
                      throw Error('successful limited batch hides omitted files');
                    }
                    await uploadFiles(many.slice(3));
                    if (batchWarning.hidden || batchWarning.textContent ||
                        status.textContent !== fmt(I.summaryOk,MAX_BROWSER_FILES)) {
                      throw Error('exact-limit batch reported omissions');
                    }
                  } finally {
                    uploadResumable = actualUpload;
                    registerUploadBatch = actualRegister;
                  }
                  const offsets = [];
                  let qaMode = 'hashMismatch';
                  let finalAckLost = false;
                  let checksumDigest;
                  let resumed;
                  let cancelArrived;
                  let cancelGate;
                  let probes = 0;
                  let signalPause;
                  const response = (id, received) => ({
                    id, received, total: CHUNK_SIZE+1, completed: received === CHUNK_SIZE+1,
                    sha256: received === CHUNK_SIZE+1 ? checksumDigest : null
                  });
                  window.fetch = async (path,options) => {
                    if (path.startsWith('/upload/status/')) {
                      probes++;
                      const id = path.split('/').pop();
                      if (qaMode === 'invalidOffset') return {ok:true,json:async()=>response(id,-1)};
                      if (qaMode === 'wrongId') return {ok:true,json:async()=>response('other',CHUNK_SIZE+1)};
                      if (qaMode === 'staleSession') return {status:404,json:async()=>{throw SyntaxError('HTML')}};
                      if (qaMode === 'cancelProbe') {
                        return new Promise((resolve,reject)=>{
                          options.signal.addEventListener('abort',()=>reject(Error('aborted')));
                          queue.querySelector('button.cancel').click();
                        });
                      }
                      if (qaMode === 'pauseProbe' && probes === 2) {
                        queue.querySelector('button').click();
                        signalPause();
                        return {ok:true,json:async()=>response(id,CHUNK_SIZE)};
                      }
                      if (qaMode === 'probeLost' && probes === 2) throw TypeError('offline');
                      if ((qaMode === 'finalAck' && finalAckLost) ||
                          (qaMode === 'probeLost' && probes === 3) || qaMode === 'already') {
                        return {ok:true,json:async()=>response(id,CHUNK_SIZE+1)};
                      }
                      return {status:404,json:async()=>({error:'upload_not_found',received:0})};
                    }
                    if (path.startsWith('/upload/cancel/') && cancelGate) {
                      cancelArrived();
                      await cancelGate;
                    }
                    return {ok:true};
                  };
                  window.XMLHttpRequest = class {
                    constructor() { this.upload = {}; this.headers = {}; }
                    open() {}
                    setRequestHeader(key,value) { this.headers[key] = value; }
                    send() {
                      const offset = Number(this.headers['X-Chunk-Offset']);
                      offsets.push(offset);
                      if (offset > 0) {
                        if ((qaMode === 'probeLost' || qaMode === 'pauseProbe') && offsets.length === 2) {
                          this.onerror();
                          return;
                        }
                        if (qaMode === 'pauseProbe') {
                          this.status = 200;
                          this.responseText = JSON.stringify(response(this.headers['X-Upload-Id'], CHUNK_SIZE+1));
                          this.onload();
                          return;
                        }
                        if (qaMode === 'finalAck' || qaMode === 'cancelBackoff') {
                          finalAckLost = qaMode === 'finalAck';
                          this.onerror();
                          if (resumed) resumed();
                          return;
                        }
                        this.status = 409;
                        this.responseText = '{"error":"hash_mismatch"}';
                      } else {
                        this.status = 200;
                        this.responseText = JSON.stringify(response(this.headers['X-Upload-Id'],CHUNK_SIZE));
                      }
                      this.onload();
                    }
                  };
                  const checksumFile = new File([new Uint8Array(CHUNK_SIZE+1)],'checksum-test.bin');
                  const nativeArrayBuffer = typeof checksumFile.arrayBuffer === 'function';
                  // API 29's stock WebView predates Blob.arrayBuffer. Adapt only
                  // this synthetic File so the desktop client can still execute
                  // its real digest and the terminal-response branch in this test.
                  if (!nativeArrayBuffer) {
                    checksumFile.arrayBuffer = () => new Promise((resolve,reject) => {
                      const reader = new FileReader();
                      reader.onload = () => resolve(reader.result);
                      reader.onerror = () => reject(reader.error);
                      reader.readAsArrayBuffer(checksumFile);
                    });
                  }
                  window.__batchQaStage = 'integrity-mismatch';
                  await uploadFiles([checksumFile]);
                  const integrityStatus = queue.querySelector('.queueMeta').textContent;
                  if (offsets.join(',') !== '0,'+CHUNK_SIZE ||
                      integrityStatus !== I.integrityFailed || input.disabled) {
                    throw Error('checksum scenario: nativeBlob=' + nativeArrayBuffer +
                      '; offsets=' + offsets.join(',') + '; terminal=' + (integrityStatus === I.integrityFailed) +
                      '; locked=' + input.disabled);
                  }
                  // If a valid final receipt already proves completion, do not
                  // emit any empty retry at EOF or show a false failure.
                  window.__batchQaStage = 'lost-final-ack';
                  qaMode = 'finalAck';
                  offsets.length = 0;
                  checksumDigest = await clientSha256(checksumFile);
                  await uploadFiles([checksumFile]);
                  if (offsets.join(',') !== '0,'+CHUNK_SIZE ||
                      !queue.querySelector('.queueHash').textContent.includes(checksumDigest) ||
                      !queue.querySelector('.queueMeta').textContent.startsWith(I.completed)) {
                    throw Error('lost final ACK was not reconciled: '+offsets.join(','));
                  }

                  // Cancel while reconnecting and hold the receiver response.
                  // The old batch must not start another chunk or release the
                  // picker until the cancel request has settled.
                  window.__batchQaStage = 'cancel-backoff';
                  qaMode = 'cancelBackoff';
                  offsets.length = 0;
                  let releaseCancel;
                  cancelGate = new Promise(resolve => { releaseCancel = resolve; });
                  const startedCancel = new Promise(resolve => { cancelArrived = resolve; });
                  const reconnecting = new Promise(resolve => { resumed = resolve; });
                  const secondRun = uploadFiles([checksumFile]);
                  try {
                    window.__batchQaStage = 'cancel-wait-reconnect';
                    await reconnecting;
                    queue.querySelector('button.cancel').click();
                    window.__batchQaStage = 'cancel-wait-receiver';
                    await startedCancel;
                    await new Promise(resolve => setTimeout(resolve,950));
                    if (offsets.join(',') !== '0,'+CHUNK_SIZE || !input.disabled) {
                      throw Error('cancellation allowed later chunk or unlocked prematurely');
                    }
                  } finally {
                    releaseCancel();
                  }
                  window.__batchQaStage = 'cancel-wait-batch';
                  await secondRun;
                  if (input.disabled || queue.querySelector('.queueMeta').textContent !== I.cancelled) {
                    throw Error('cancel did not settle the batch');
                  }
                  // Loss of the final ACK *and* the first status response must
                  // not replay a payload at a stale offset.
                  resumed = null;
                  cancelGate = null;
                  window.__batchQaStage = 'lost-status-response';
                  qaMode = 'probeLost';
                  probes = offsets.length = 0;
                  await uploadFiles([checksumFile]);
                  if (probes !== 3 || offsets.join(',') !== '0,'+CHUNK_SIZE ||
                      !queue.querySelector('.queueMeta').textContent.startsWith(I.completed)) {
                    throw Error('blind retry after lost status: '+offsets.join(','));
                  }

                  window.__batchQaStage = 'pause-during-status';
                  qaMode = 'pauseProbe';
                  probes = offsets.length = 0;
                  const pauseSeen = new Promise(resolve => { signalPause = resolve; });
                  const pausedRun = uploadFiles([checksumFile]);
                  await pauseSeen;
                  await new Promise(resolve => setTimeout(resolve,0));
                  if (!input.disabled || offsets.length !== 2 ||
                      !queue.querySelector('.queueMeta').textContent.startsWith(I.paused)) {
                    throw Error('pause ignored during reconnection');
                  }
                  queue.querySelector('button').click();
                  window.__batchQaStage = 'resume-batch';
                  await pausedRun;
                  if (offsets.join(',') !== '0,'+CHUNK_SIZE+','+CHUNK_SIZE ||
                      !queue.querySelector('.queueMeta').textContent.startsWith(I.completed)) {
                    throw Error('resume did not use receiver offset');
                  }

                  for (const mode of ['invalidOffset','wrongId','staleSession','cancelProbe','already']) {
                    window.__batchQaStage = 'status-'+mode;
                    qaMode = mode;
                    probes = offsets.length = 0;
                    await uploadFiles([checksumFile]);
                    const label = mode === 'cancelProbe' ? I.cancelled :
                      (mode === 'already' ? I.alreadyCompleted : I.notTransferred);
                    if (offsets.length || probes !== 1 || input.disabled ||
                        !queue.querySelector('.queueMeta').textContent.startsWith(label)) {
                      throw Error('invalid upload state: '+mode);
                    }
                  }
                  window.__batchQaStage = 'completed';
                  window.__batchQa = 'PASS';
                })().catch(e => { window.__batchQa = 'FAIL: ' + e.message; });
                """.trimIndent()
            instrumentation.runOnMainSync { webView.evaluateJavascript(scenario, null) }

            // This combined fixture exercises real 4 MiB WebCrypto and several
            // deliberate 800/1600/950 ms waits. Ten seconds is not a product
            // liveness requirement and can expire on a contended emulator.
            // Keep a finite completion deadline and retain every JS assertion.
            val deadline = SystemClock.elapsedRealtime() + 30_000
            var result: String?
            do {
                val evaluated = CountDownLatch(1)
                result = null
                instrumentation.runOnMainSync {
                    webView.evaluateJavascript("window.__batchQa || 'pending'") { value ->
                        result = value
                        evaluated.countDown()
                    }
                }
                assertTrue("Missing WebView callback", evaluated.await(5, TimeUnit.SECONDS))
                if (result != "\"pending\"") break
                SystemClock.sleep(30)
            } while (SystemClock.elapsedRealtime() < deadline)
            var stage: String? = null
            if (result != "\"PASS\"") {
                val evaluatedStage = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    webView.evaluateJavascript("window.__batchQaStage || 'not-started'") { value ->
                        stage = value
                        evaluatedStage.countDown()
                    }
                }
                if (!evaluatedStage.await(5, TimeUnit.SECONDS)) stage = "unavailable"
            }
            assertEquals("Browser fixture stage: $stage", "\"PASS\"", result)
        } finally {
            instrumentation.runOnMainSync { view?.destroy() }
            server.stop()
        }
    }

    private fun makeMediaStoreFile(data: ByteArray): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "e2e-${UUID.randomUUID()}.bin")
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Send to PC QA/")
            put(MediaStore.Downloads.IS_PENDING, 0)
        }
        val uri = context.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
        ) ?: error("Cannot prepare synthetic Android MediaStore fixture")
        context.contentResolver.openOutputStream(uri, "w")!!.use { it.write(data) }
        return uri
    }

    private fun authenticate(port: Int, session: TransferSession): String {
        val auth = request(port, session.tlsFingerprintSha256, "POST",
            "/quick-auth", body = "code=${session.quickCode}".toByteArray())
        assertEquals(303, auth.code)
        val cookie = auth.headers["set-cookie"] ?: error("sid cookie missing")
        assertTrue(cookie.contains("; Secure; HttpOnly; SameSite=Strict"))
        return cookie.substringBefore(';')
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 255)
        }

    private data class Response(
        val code: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private fun pinnedTlsContext(fingerprint: String): SSLContext {
        val pin = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(
                chain: Array<X509Certificate>, authType: String
            ) = throw CertificateException("Client certificate is not expected")
            override fun checkServerTrusted(
                chain: Array<X509Certificate>, authType: String
            ) {
                val certificate = chain.firstOrNull()
                    ?: throw CertificateException("Missing server certificate")
                certificate.checkValidity()
                if (LocalTlsIdentity.sha256Fingerprint(certificate) != fingerprint) {
                    throw CertificateException("TLS fingerprint mismatch")
                }
            }
        }
        val tls = SSLContext.getInstance("TLS")
        tls.init(null, arrayOf(pin), null)
        return tls
    }

    private fun rawDownload(
        port: Int,
        session: TransferSession,
        item: SharedItem,
        cookie: String,
        range: String? = null
    ): Response {
        val tls = pinnedTlsContext(session.tlsFingerprintSha256)
        val bytes = (tls.socketFactory.createSocket("127.0.0.1", port) as javax.net.ssl.SSLSocket).use { socket ->
            socket.soTimeout = 12_000
            socket.startHandshake()
            val request = buildString {
                append("GET /download/${session.token}/${item.id} HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Cookie: $cookie\r\n")
                append("Connection: close\r\n")
                range?.let { append("Range: $it\r\n") }
                append("\r\n")
            }
            socket.outputStream.apply {
                write(request.toByteArray(StandardCharsets.US_ASCII))
                flush()
            }
            socket.inputStream.readBytes()
        }
        // ISO-8859-1 maps every byte exactly, so the separator index
        // corresponds to the original binary response offset.
        val headerAndBody = bytes.toString(StandardCharsets.ISO_8859_1)
        val split = headerAndBody.indexOf("\r\n\r\n")
        check(split >= 0)
        val lines = headerAndBody.substring(0, split).split("\r\n")
        val code = lines.first().split(' ')[1].toInt()
        val headers = lines.drop(1).associate {
            it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
        }
        return Response(code, headers, bytes.copyOfRange(split + 4, bytes.size))
    }

    private fun request(
        port: Int,
        fingerprint: String,
        method: String,
        path: String,
        cookie: String? = null,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null
    ): Response {
        val tls = pinnedTlsContext(fingerprint)
        val connection = URL("https://127.0.0.1:$port$path")
            .openConnection() as HttpsURLConnection
        try {
            connection.sslSocketFactory = tls.socketFactory
            connection.hostnameVerifier = javax.net.ssl.HostnameVerifier { host, _ ->
                host == "127.0.0.1"
            }
            connection.connectTimeout = 5_000
            connection.readTimeout = 12_000
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Connection", "close")
            cookie?.let { connection.setRequestProperty("Cookie", it) }
            headers.forEach { (key, value) ->
                connection.setRequestProperty(key, value)
            }
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val stream = if (status >= HttpURLConnection.HTTP_BAD_REQUEST) {
                connection.errorStream
            } else {
                connection.inputStream
            }
            val response = stream?.use { it.readBytes() } ?: ByteArray(0)
            val fields = connection.headerFields
                .filterKeys { it != null }
                .mapKeys { it.key.lowercase() }
                .mapValues { it.value.firstOrNull().orEmpty() }
            return Response(status, fields, response)
        } finally {
            connection.disconnect()
        }
    }
}
