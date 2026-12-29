package com.riccardopinato.inviaalpc.transfer

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class DownloadResponseBodyTest {
    private val data = byteArrayOf(21, 8, 90, 12, 49)

    private fun write(
        start: Long,
        length: Long?,
        total: Long?,
        source: InputStream = data.inputStream(),
        output: OutputStream = ByteArrayOutputStream(),
        onHeaders: () -> Unit = {},
        onProgress: (Long, Int) -> Unit = { _, _ -> }
    ) = DownloadResponseBody.send(source, output, start, length, total, 2, onHeaders, onProgress)

    @Test
    fun outboundContentTypeAcceptsAsciiMediaEssenceAndDropsParameters() {
        assertEquals("image/png", DownloadContentType.fromProvider("image/png"))
        assertEquals(
            "application/vnd.example\$&",
            DownloadContentType.fromProvider("application/vnd.example\$&")
        )
        assertEquals(
            "application/vnd.example+json",
            DownloadContentType.fromProvider("application/vnd.example+json")
        )
        assertEquals(
            "text/plain",
            DownloadContentType.fromProvider("text/plain; charset=UTF-8")
        )
    }

    @Test
    fun outboundContentTypeRejectsControlAndMalformedProviderValues() {
        for (raw in listOf(
            null, "", "image", "image/*", "image/png/extra",
            "image/png\r", "image/png\n", "text/plain; x=\t",
            "image/pñg", "a".repeat(256)
        )) {
            assertEquals("application/octet-stream", DownloadContentType.fromProvider(raw))
        }
    }

    @Test
    fun fullKnownResponseIsByteExactAndCountsActualBytes() {
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<Long>()
        var headers = 0
        val result = write(0, 5, 5, output = output, onHeaders = { headers++ },
            onProgress = { sent, _ -> progress += sent })
        assertEquals(1, headers)
        assertArrayEquals(data, output.toByteArray())
        assertEquals(listOf(2L, 4L, 5L), progress)
        assertEquals(5L, result.sentBytes)
        assertTrue(result.wholeFileServed)
    }

    @Test
    fun tailAndRepeatedTailNeverClaimCompleteFile() {
        repeat(2) {
            val output = ByteArrayOutputStream()
            val progress = mutableListOf<Long>()
            val result = write(4, 1, 5, output = output, onProgress = { sent, _ -> progress += sent })
            assertArrayEquals(byteArrayOf(49), output.toByteArray())
            assertEquals(listOf(1L), progress)
            assertEquals(1L, result.sentBytes)
            assertFalse(result.wholeFileServed)
        }
    }

    @Test
    fun legitimatePartialPrefixAndMiddleRemainSuccessfulButIncomplete() {
        listOf(0L to 2L, 1L to 2L).forEach { (start, length) ->
            val output = ByteArrayOutputStream()
            val result = write(start, length, 5, output = output)
            assertArrayEquals(data.copyOfRange(start.toInt(), (start + length).toInt()), output.toByteArray())
            assertEquals(length, result.sentBytes)
            assertFalse(result.wholeFileServed)
        }
        // A 206 range spanning the entire representation is equivalent to a
        // full response for body accounting; HTTP status is tested separately.
        assertTrue(write(0, 5, 5).wholeFileServed)
    }

    @Test
    fun knownShortBodyThrowsRatherThanReturningReceipt() {
        val output = ByteArrayOutputStream()
        var headers = 0
        assertTrue(runCatching {
            write(0, 6, 6, output = output, onHeaders = { headers++ })
        }.exceptionOrNull() is EOFException)
        assertEquals(1, headers)
        assertArrayEquals(data, output.toByteArray())
    }

    @Test
    fun unavailableOffsetFailsBeforeHeaders() {
        var headers = 0
        assertTrue(runCatching {
            write(6, 1, 7, onHeaders = { headers++ })
        }.exceptionOrNull() is EOFException)
        assertEquals(0, headers)
    }

    @Test
    fun unknownLengthRequiresCleanEofAndEmptyKnownResponseIsValid() {
        val output = ByteArrayOutputStream()
        val result = write(0, null, null, output = output)
        assertArrayEquals(data, output.toByteArray())
        assertEquals(5L, result.sentBytes)
        assertTrue(result.wholeFileServed)
        assertTrue(write(0, 0, 0, source = byteArrayOf().inputStream()).wholeFileServed)
    }

    @Test
    fun abortWriteFlushAndSourceCloseNeverReturnReceipt() {
        var closed = false
        val source = object : ByteArrayInputStream(data) {
            override fun close() { closed = true }
        }
        val abort = object : OutputStream() {
            override fun write(b: Int) { throw IOException("client abort") }
        }
        assertTrue(runCatching { write(0, 5, 5, source, abort) }.exceptionOrNull() is IOException)
        assertTrue(closed)

        val badFlush = object : ByteArrayOutputStream() {
            override fun flush() { throw IOException("flush failed") }
        }
        assertTrue(runCatching { write(0, 5, 5, output = badFlush) }.exceptionOrNull() is IOException)

        val badClose = object : ByteArrayInputStream(data) {
            override fun close() { throw IOException("source close failed") }
        }
        assertTrue(runCatching { write(0, 5, 5, source = badClose) }.exceptionOrNull() is IOException)
    }

    @Test
    fun unknownLengthZeroProgressIsNotCleanEof() {
        val source = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertTrue(runCatching { write(0, null, null, source = source) }.exceptionOrNull() is IOException)
    }

    @Test
    fun downloadCompletionDoesNotFlushTransportAgainDuringHandlerCleanup() {
        var flushes = 0
        val transport = object : ByteArrayOutputStream() {
            override fun flush() {
                flushes++
                if (flushes > 1) throw IOException("redundant flush")
            }
        }
        val output = DownloadResponseOutput(transport)
        assertTrue(write(0, 5, 5, output = output).wholeFileServed)
        assertTrue(output.started)
        output.finish()
        output.finish()
        assertEquals(1, flushes)
        assertArrayEquals(data, transport.toByteArray())
    }

    @Test
    fun uncertainTransportFlushIsNeverRetriedByCleanup() {
        val delivered = ByteArrayOutputStream()
        var writes = 0
        val transport = object : OutputStream() {
            override fun write(b: Int) = error("unexpected byte write")
            override fun write(b: ByteArray, off: Int, len: Int) {
                writes++
                delivered.write(b, off, 1)
                throw IOException("partial buffer delivery")
            }
        }
        val output = DownloadResponseOutput(java.io.BufferedOutputStream(transport, 32))
        assertTrue(runCatching { write(0, 5, 5, output = output) }.exceptionOrNull() is IOException)
        assertTrue(output.started)
        output.finish()
        assertTrue(runCatching { output.flush() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { output.write(data) }.exceptionOrNull() is IOException)
        assertEquals(1, writes)
        assertArrayEquals(byteArrayOf(data[0]), delivered.toByteArray())
    }

    @Test
    fun uncertainDirectTransportWriteIsNeverFlushedOrRetried() {
        var writes = 0
        var flushes = 0
        val transport = object : OutputStream() {
            override fun write(b: Int) {
                writes++
                throw IOException("uncertain write")
            }
            override fun flush() { flushes++ }
        }
        val output = DownloadResponseOutput(transport)
        assertTrue(runCatching { write(0, 5, 5, output = output) }.exceptionOrNull() is IOException)
        assertTrue(output.started)
        output.finish()
        assertEquals(1, writes)
        assertEquals(0, flushes)
    }

    @Test
    fun sourceShortfallCanFinishKnownGoodPrefixWithoutSecondResponse() {
        val transport = ByteArrayOutputStream()
        val output = DownloadResponseOutput(java.io.BufferedOutputStream(transport, 32))
        assertTrue(runCatching { write(0, 6, 6, output = output) }.exceptionOrNull() is EOFException)
        assertTrue(output.started)
        assertEquals(0, transport.size())
        output.finish()
        output.finish()
        assertArrayEquals(data, transport.toByteArray())
    }

    @Test
    fun headersNeverAttemptedLeavesPreResponseErrorPathAvailable() {
        val transport = ByteArrayOutputStream()
        val output = DownloadResponseOutput(transport)
        assertTrue(runCatching { write(6, 1, 7, output = output) }.exceptionOrNull() is EOFException)
        assertFalse(output.started)
        output.write(42)
        output.finish()
        assertArrayEquals(byteArrayOf(42), transport.toByteArray())
    }
}
