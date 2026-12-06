package com.riccardopinato.inviaalpc.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.PeerConnection
import java.security.MessageDigest
import android.net.Uri
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/**
 * Executed only by the explicit Android + headless Chromium CI harness.
 * Needs adb reverse to a localhost-only staging Node server; it does not
 * contact any public endpoint or the user's PC/phone.
 */
@RunWith(AndroidJUnit4::class)
class AndroidChromiumInteropInstrumentedTest {
    @Test
    fun androidAndChromiumExchangeFileAndAck() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val origin = requireNotNull(args.getString("remoteOrigin")) { "Missing remoteOrigin" }
        // In the CI harness this opaque payload is handed off in-process;
        // it models the exact QR contents, NOT a physical QR scanner.
        val encodedQr = requireNotNull(args.getString("remoteQrPayload")) { "Missing out-of-band QR" }
        val qr = RemoteDtlsQrBinding.fromEncodedQr(encodedQr, origin)
        val id = qr.id
        val token = qr.phoneToken
        val turnUrl = args.getString("remoteTurnUrl")
        val useTurn = turnUrl != null
        // This is a debug-only CI experiment, never a production TURN configuration.
        // 10.0.2.2 is the Android emulator's fixed host-loopback alias.
        val iceServers = if (useTurn) {
            require(Regex("turn:10\\.0\\.2\\.2:[0-9]{2,5}").matches(turnUrl!!)) {
                "Not a local emulator TURN endpoint"
            }
            val username = requireNotNull(args.getString("remoteTurnUsername"))
            val credential = requireNotNull(args.getString("remoteTurnCredential"))
            listOf(
                PeerConnection.IceServer.builder(turnUrl)
                    .setUsername(username)
                    .setPassword(credential)
                    .createIceServer()
            )
        } else emptyList()
        val bridge = AndroidRemoteSignalBridge(origin, id, token)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val errors = ConcurrentLinkedQueue<String>()
        val states = ConcurrentLinkedQueue<String>()
        val sentSignals = ConcurrentLinkedQueue<String>()
        val receivedSignals = ConcurrentLinkedQueue<String>()
        val fromBrowser = AtomicReference<ByteArray>()
        val fromBrowserV2 = AtomicReference<ByteArray>()
        val peer = AndroidWebRtcStagingPeer(
            InstrumentationRegistry.getInstrumentation().targetContext,
            isOfferer = false,
            onSignal = { kind, payload ->
                sentSignals.add(kind)
                scope.launch {
                    try {
                        bridge.post(kind, payload)
                    } catch (error: Exception) {
                        errors.add("send_${error.message}")
                    }
                }
            },
            onFile = { _, data, _ -> fromBrowser.set(data) },
            onStatus = { status ->
                states.add(status)
                if (status.contains("error") || status.contains("rejected")) errors.add(status)
            },
            iceServers = iceServers,
            relayOnly = useTurn,
            qrBinding = qr.binding,
            onFileV2 = { _, file, _ -> fromBrowserV2.set(file.readBytes()) }
        )
        try {
            var cursor = 0L
            val opened = withTimeoutOrNull(45_000) {
                while (!peer.ready) {
                    val batch = bridge.poll(cursor)
                    batch.messages.forEach { signal ->
                        receivedSignals.add(signal.kind)
                        peer.receiveSignal(signal.kind, signal.payload)
                    }
                    cursor = batch.cursor
                    delay(90)
                }
                true
            } == true
            assertTrue(
                "ICE/DTLS not open: cursor=$cursor received=$receivedSignals " +
                    "sent=$sentSignals states=$states errors=$errors",
                opened
            )
            val outgoing = ByteArray(98343) { i -> ((i * 43 + 17) and 255).toByte() }
            val sentHash = peer.sendFile("android-to-chromium.bin", outgoing)
            assertEquals(sha256(outgoing), sentHash)
            val incoming = withTimeout(35_000) {
                while (fromBrowser.get() == null) delay(50)
                fromBrowser.get()!!
            }
            val expected = ByteArray(32791) { i -> ((i * 19 + 3) and 255).toByte() }
            assertArrayEquals(expected, incoming)
            // Browser v2 uses bounded slices and checkpoints to the Android
            // private journal. Check the real native received file bytes.
            val inboundV2 = withTimeout(60_000) {
                while (fromBrowserV2.get() == null) delay(50)
                fromBrowserV2.get()!!
            }
            val expectedV2 = ByteArray(262183) { i -> ((i * 29 + 11) and 255).toByte() }
            assertArrayEquals(expectedV2, inboundV2)

            val nativeV2Bytes = ByteArray(327935) { i ->
                ((i * 13 + 19) and 255).toByte()
            }
            val localFile = File(
                InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
                "interop-native-v2.bin"
            )
            try {
                localFile.writeBytes(nativeV2Bytes)
                val outboundV2 = peer.prepareFileV2(Uri.fromFile(localFile))
                assertEquals(nativeV2Bytes.size.toLong(), outboundV2.size)
                val sentV2Hash = peer.sendFileV2(outboundV2)
                assertEquals(sha256(nativeV2Bytes), sentV2Hash)
            } finally {
                localFile.delete()
            }
            assertTrue("Unexpected signaling or native errors: $errors", errors.isEmpty())
        } finally {
            peer.close()
            scope.cancel()
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
