package com.riccardopinato.inviaalpc.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RemoteV2JournalInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun expectRejected(action: () -> Unit) {
        var rejected = false
        try { action() } catch (_: Exception) { rejected = true }
        assertTrue("untrusted offset/manifest must fail closed", rejected)
    }

    @Test
    fun diskCheckpointSurvivesReinstantiationAndCommitsOnlyAfterSha256() {
        val bytes = ByteArray(2 * 16384 + 73) { ((it * 43 + 17) and 255).toByte() }
        val manifest = RemoteV2Journal.Manifest(
            UUID.randomUUID().toString(), "proof.bin",
            bytes.size.toLong(), RemoteV2Journal.digest(bytes)
        )
        val journal = RemoteV2Journal(context)
        val session = journal.open(manifest)
        assertEquals(0L, session.offset)
        session.write(bytes.copyOfRange(0, 16384), 0)
        val recovered = RemoteV2Journal(context).open(manifest)
        assertEquals(16384L, recovered.offset)
        recovered.write(bytes.copyOfRange(16384, 32768), 16384)
        recovered.write(bytes.copyOfRange(32768, bytes.size), 32768)
        val finalized = recovered.finalizeToPrivateFile()
        assertArrayEquals(bytes, finalized.readBytes())
        assertTrue(RemoteV2Journal(context).open(manifest).isCompleted())
        // A transfer cancel must not delete an already verified user file.
        recovered.discardIncomplete()
        assertTrue(finalized.exists())
    }

    @Test
    fun rejectsWrongResumeMetadataOffsetAndOversizedManifest() {
        val bytes = ByteArray(32768) { it.toByte() }
        val manifest = RemoteV2Journal.Manifest(
            UUID.randomUUID().toString(), "alpha.bin",
            bytes.size.toLong(), RemoteV2Journal.digest(bytes)
        )
        val journal = RemoteV2Journal(context)
        val handle = journal.open(manifest)
        handle.write(bytes.copyOfRange(0, 16384), 0)
        expectRejected { handle.write(bytes.copyOfRange(16384, 32768), 0) }
        expectRejected {
            journal.open(manifest.copy(sha256 = "0".repeat(64)))
        }
        expectRejected {
            journal.open(manifest.copy(name = "other.bin"))
        }
        expectRejected {
            journal.open(manifest.copy(size = 9L * 1024L * 1024L * 1024L))
        }
        expectRejected {
            journal.open(manifest.copy(id = "../../private"))
        }
        handle.discardIncomplete()
    }

    @Test
    fun corruptPayloadFailsFinalSha256AndClearsUntrustedPartial() {
        val size = 16384
        val expected = ByteArray(size) { 5 }
        val manifest = RemoteV2Journal.Manifest(
            UUID.randomUUID().toString(), "bad.bin",
            size.toLong(), RemoteV2Journal.digest(expected)
        )
        val journal = RemoteV2Journal(context)
        val handle = journal.open(manifest)
        handle.write(ByteArray(size) { 7 }, 0)
        expectRejected { handle.finalizeToPrivateFile() }
        assertEquals(0L, RemoteV2Journal(context).open(manifest).offset)
    }
}
