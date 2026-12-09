package com.riccardopinato.inviaalpc.transfer

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Base64

/** Exact JS/WebCrypto ↔ Android HMAC transcript interoperability evidence. */
@RunWith(AndroidJUnit4::class)
class RemoteDtlsQrBindingInstrumentedTest {
    private val id = "A".repeat(32)
    private val secret = "A".repeat(43) // base64url of exactly 32 zero bytes
    private val fingerprint = (0 until 32).joinToString(":") { "%02X".format(it) }
    private val sdp = "v=0\r\na=fingerprint:sha-256 $fingerprint\r\na=setup:actpass\r\n"

    private fun expectRejected(block: () -> Unit) {
        var rejected = false
        try { block() } catch (_: Exception) { rejected = true }
        assertTrue("Tampered or unpaired SDP must be rejected", rejected)
    }

    @Test
    fun exactBrowserHmacVectorIsVerifiedByAndroid() {
        val binding = RemoteDtlsQrBinding(id, secret)
        assertEquals(
            "-kiOC5poJRS3HadMKiUnfO70hn2qK64YL6MsBGg2s5I",
            binding.proof("offer", sdp)
        )
        val verified = binding.verify("offer", sdp,
            "-kiOC5poJRS3HadMKiUnfO70hn2qK64YL6MsBGg2s5I")
        assertEquals(
            "6da262672a5af39ba3c445c0f1fa1b03821562c3e8d0e9aec53e431c0c1ec046",
            verified.sdpSha256
        )
        assertEquals(fingerprint, verified.fingerprint)
    }

    @Test
    fun rejectsMutatedSdpWrongSessionRoleOrQrKey() {
        val binding = RemoteDtlsQrBinding(id, secret)
        val valid = binding.proof("offer", sdp)
        expectRejected { binding.verify("offer", sdp.replace("actpass", "active"), valid) }
        expectRejected { binding.verify("answer", sdp, valid, "0".repeat(64)) }
        expectRejected { RemoteDtlsQrBinding("B".repeat(32), secret).verify("offer", sdp, valid) }
        expectRejected { RemoteDtlsQrBinding(id, "B".repeat(43)).verify("offer", sdp, valid) }
        expectRejected { binding.verify("offer", sdp.replace("sha-256", "sha-1"), valid) }
        expectRejected { binding.verify("offer", sdp + "a=fingerprint:sha-256 " +
            "FF:".repeat(31) + "FF\r\n", valid) }
    }

    @Test
    fun acceptsExplicitPinnedHttpsOriginAndRejectsPlainHttpRemote() {
        val now = System.currentTimeMillis()
        val payload = JSONObject()
            .put("v", 1)
            .put("purpose", RemoteDtlsQrBinding.PURPOSE)
            .put("origin", "https://wan.example.test")
            .put("id", id)
            .put("phoneToken", "B".repeat(43))
            .put("expiresAt", now + 120000)
            .put("pairingKey", secret)
            .toString()
        assertEquals(
            id,
            RemoteDtlsQrBinding.fromScannedQr(payload, "https://wan.example.test", now).id
        )
        expectRejected {
            RemoteDtlsQrBinding.fromScannedQr(payload, "https://lookalike.example.test", now)
        }
        val httpPayload = JSONObject(payload)
            .put("origin", "http://wan.example.test")
            .toString()
        expectRejected {
            RemoteDtlsQrBinding.fromScannedQr(httpPayload, "http://wan.example.test", now)
        }
    }

    @Test
    fun acceptsOnlyUnexpiredQrFromExplicitLoopbackOrigin() {
        val now = System.currentTimeMillis()
        val payload = JSONObject()
            .put("v", 1)
            .put("purpose", RemoteDtlsQrBinding.PURPOSE)
            .put("origin", "http://127.0.0.1:18734")
            .put("id", id)
            .put("phoneToken", "B".repeat(43))
            .put("expiresAt", now + 120000)
            .put("pairingKey", secret)
            .toString()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
        val session = RemoteDtlsQrBinding.fromEncodedQr(encoded, "http://127.0.0.1:18734", now)
        val scanned = RemoteDtlsQrBinding.fromScannedQr(
            payload, "http://127.0.0.1:18734", now)
        assertEquals(id, scanned.id)
        assertEquals(session.binding.proof("offer", sdp), scanned.binding.proof("offer", sdp))
        assertEquals(id, session.id)
        assertEquals("-kiOC5poJRS3HadMKiUnfO70hn2qK64YL6MsBGg2s5I",
            session.binding.proof("offer", sdp))
        expectRejected { RemoteDtlsQrBinding.fromEncodedQr(encoded, "http://127.0.0.1:9999", now) }
        expectRejected { RemoteDtlsQrBinding.fromEncodedQr(encoded, "http://127.0.0.1:18734", now + 120001) }
    }
}
