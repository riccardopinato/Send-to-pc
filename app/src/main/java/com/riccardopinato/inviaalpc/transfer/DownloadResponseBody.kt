package com.riccardopinato.inviaalpc.transfer

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.min

/**
 * ContentResolver MIME values cross a provider IPC boundary. Only an ASCII
 * media-type essence may enter the HTTP Content-Type header. Parameters are
 * not needed for attachment downloads and are deliberately not forwarded.
 */
internal object DownloadContentType {
    private const val FALLBACK = "application/octet-stream"
    private val mediaType = Regex(
        "[A-Za-z0-9][A-Za-z0-9!#\/**
 * Counts only bytes actually written^_.+-]{0,126}/" +
            "[A-Za-z0-9][A-Za-z0-9!#\/**
 * Counts only bytes actually written^_.+-]{0,126}"
    )

    fun fromProvider(raw: String?): String {
        if (raw == null || raw.length > 255 || raw.any { it !in ' '..'~' }) {
            return FALLBACK
        }
        val essence = raw.substringBefore(';').trim()
        return essence.takeIf(mediaType::matches) ?: FALLBACK
    }
}

/**
 * Counts only bytes actually written in this response. HTTP range offsets are
 * not evidence of earlier deliveries; separate requests (possibly from other
 * browsers or source revisions) cannot be assembled into a completion receipt.
 */
internal object DownloadResponseBody {

    data class Result(val sentBytes: Long, val wholeFileServed: Boolean)

    /**
     * Owns and closes the source. A result is available only after exact
     * known-length copy (or clean EOF), output flush and source close succeed.
     * This covers the captured length, not an unchanged source revision or
     * proof the browser saved the file.
     */
    fun send(
        source: InputStream,
        output: OutputStream,
        start: Long,
        responseLength: Long?,
        totalBytes: Long?,
        bufferSize: Int,
        onHeaders: () -> Unit,
        onProgress: (sentBytes: Long, readBytes: Int) -> Unit
    ): Result = source.use { input ->
        require(start >= 0L && bufferSize > 0)
        require(responseLength == null || responseLength >= 0L)
        if (totalBytes != null) {
            require(totalBytes >= 0L && start <= totalBytes)
            require(responseLength != null && responseLength <= totalBytes - start)
        } else {
            // The server can only advertise an unknown-length full response.
            require(start == 0L && responseLength == null)
        }
        // Seek before committing headers: an unavailable range cannot produce
        // a successful partial response with bytes from the wrong offset.
        skipExactly(input, start)
        onHeaders()

        val buffer = ByteArray(bufferSize)
        var sent = 0L
        var remaining = responseLength
        while (remaining == null || remaining > 0L) {
            val wanted = remaining?.let { min(it, buffer.size.toLong()).toInt() } ?: buffer.size
            val read = input.read(buffer, 0, wanted)
            if (read < 0) {
                if (remaining != null) throw EOFException("Incomplete download response")
                break
            }
            if (read == 0) throw IOException("Download source made no progress")
            output.write(buffer, 0, read)
            sent += read
            remaining = remaining?.minus(read.toLong())
            onProgress(sent, read)
        }
        output.flush()

        Result(
            sentBytes = sent,
            wholeFileServed = start == 0L && (totalBytes == null || sent == totalBytes)
        )
    }

    private fun skipExactly(source: InputStream, offset: Long) {
        var remaining = offset
        while (remaining > 0L) {
            val skipped = source.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                if (source.read() == -1) throw EOFException("Download range source unavailable")
                remaining--
            }
        }
    }
}

/**
 * Download-only wrapper around the socket buffer. A transport failure may
 * have delivered some bytes before throwing; no later write/flush may retry
 * that uncertain buffer. A source-only failure can finish the known-good
 * prefix without ever inventing a second HTTP response.
 */
internal class DownloadResponseOutput(private val delegate: OutputStream) : OutputStream() {
    var started: Boolean = false
        private set
    private var pending = false
    private var failed = false

    override fun write(b: Int) = attemptWrite { delegate.write(b) }

    override fun write(b: ByteArray, off: Int, len: Int) =
        attemptWrite { delegate.write(b, off, len) }

    private inline fun attemptWrite(action: () -> Unit) {
        checkTransport()
        started = true
        pending = true
        try {
            action()
        } catch (error: Exception) {
            failed = true
            throw error
        }
    }

    override fun flush() {
        checkTransport()
        if (!pending) return
        try {
            delegate.flush()
            pending = false
        } catch (error: Exception) {
            failed = true
            throw error
        }
    }

    /** Flush an unflushed, non-failed response exactly once. */
    fun finish() {
        if (!failed && pending) flush()
    }

    private fun checkTransport() {
        if (failed) throw IOException("Download transport already failed")
    }
}
