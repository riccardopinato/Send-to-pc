package com.riccardopinato.inviaalpc.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/**
 * Two real native PeerConnections on one Android emulator. It verifies
 * SDP/ICE negotiation and native DataChannel binary framing/ACK in both
 * directions WITHOUT claiming browser interoperability or remote networks.
 */
@RunWith(AndroidJUnit4::class)
class AndroidWebRtcDataChannelInstrumentedTest {
    @Test
    fun twoNativePeersExchangeBinaryAndVerifySha256() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val toAnswerer = ConcurrentLinkedQueue<Pair<String, String>>()
        val toOfferer = ConcurrentLinkedQueue<Pair<String, String>>()
        val receivedByPhone = AtomicReference<ByteArray>()
        val receivedByPc = AtomicReference<ByteArray>()
        val errors = ConcurrentLinkedQueue<String>()
        val offerer = AndroidWebRtcStagingPeer(
            ctx, true,
            onSignal = { kind, payload -> toAnswerer.add(kind to payload) },
            onFile = { _, bytes, _ -> receivedByPc.set(bytes) },
            onStatus = { status -> if (status.contains("error") || status.contains("rejected")) errors.add(status) }
        )
        val answerer = AndroidWebRtcStagingPeer(
            ctx, false,
            onSignal = { kind, payload -> toOfferer.add(kind to payload) },
            onFile = { _, bytes, _ -> receivedByPhone.set(bytes) },
            onStatus = { status -> if (status.contains("error") || status.contains("rejected")) errors.add(status) }
        )
        try {
            offerer.startOffer()
            val deadline = System.currentTimeMillis() + 45_000
            while (!(offerer.ready && answerer.ready) && System.currentTimeMillis() < deadline) {
                var signal = toAnswerer.poll()
                while (signal != null) {
                    answerer.receiveSignal(signal.first, signal.second)
                    signal = toAnswerer.poll()
                }
                signal = toOfferer.poll()
                while (signal != null) {
                    offerer.receiveSignal(signal.first, signal.second)
                    signal = toOfferer.poll()
                }
                Thread.sleep(25)
            }
            assertTrue("Native WebRTC channel did not open: $errors", offerer.ready && answerer.ready)
            val payload = ByteArray(160 * 1024) { i -> ((i * 43 + 17) and 255).toByte() }
            val hash = runBlocking { offerer.sendFile("android-to-peer.bin", payload) }
            assertEquals(sha256(payload), hash)
            assertArrayEquals(payload, receivedByPhone.get())

            val reverse = ByteArray(12345) { i -> ((i * 19 + 3) and 255).toByte() }
            val reversed = runBlocking { answerer.sendFile("peer-to-android.bin", reverse) }
            assertEquals(sha256(reverse), reversed)
            assertArrayEquals(reverse, receivedByPc.get())
            assertTrue("Unexpected peer errors: $errors", errors.isEmpty())
        } finally {
            offerer.close()
            answerer.close()
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
