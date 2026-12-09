package com.riccardopinato.inviaalpc.transfer

import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * DEBUG ONLY — verified out-of-band QR key binds both WebRTC SDP certificate
 * fingerprints to the exact one-time session and offer/answer transcript.
 * This is separate from bearer capabilities for the local signaling relay.
 * Production transport and physical QR scanner are deliberately NOT enabled.
 */
class RemoteDtlsQrBinding(
    private val sessionId: String,
    pairingKey: String
) {
    // Public nested type is referenced by the debug Activity; do not
    // define it inside Companion, where the qualified name is different.
    data class QrSession(
        val origin: String,
        val id: String,
        val phoneToken: String,
        val binding: RemoteDtlsQrBinding
    )

    companion object {
        const val PURPOSE = "send-to-pc-remote-dtls-v1"
        const val MAX_TTL_MS = 10 * 60_000L
        private val idPattern = Regex("[A-Za-z0-9_-]{32}")
        private val tokenPattern = Regex("[A-Za-z0-9_-]{43}")
        private val hashPattern = Regex("[0-9a-f]{64}")
        private val fingerprintPattern = Regex(
            "a=fingerprint:sha-256 ((?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2})",
            RegexOption.IGNORE_CASE
        )

        // Physical camera scans yield the raw JSON content; the emulator CI
        // sends the same data as base64url solely to protect shell escaping.
        // Both paths share the identical strict validation and origin pinning.
        fun fromScannedQr(
            qrText: String,
            expectedOrigin: String,
            now: Long = System.currentTimeMillis()
        ): QrSession {
            require(qrText.length in 100..1500) { "invalid_qr" }
            val encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(qrText.toByteArray(Charsets.UTF_8))
            return fromEncodedQr(encoded, expectedOrigin, now)
        }

        fun fromEncodedQr(
            encoded: String,
            expectedOrigin: String,
            now: Long = System.currentTimeMillis()
        ): QrSession {
            require(encoded.length in 100..2500 && Regex("[A-Za-z0-9_-]+").matches(encoded)) {
                "invalid_qr"
            }
            val decoded = Base64.getUrlDecoder().decode(encoded)
            require(decoded.size <= 1500) { "invalid_qr" }
            val qr = JSONObject(String(decoded, Charsets.UTF_8))
            require(qr.getInt("v") == 1 && qr.getString("purpose") == PURPOSE) { "invalid_qr" }
            val id = qr.getString("id")
            val phoneToken = qr.getString("phoneToken")
            require(idPattern.matches(id) && tokenPattern.matches(phoneToken)) { "invalid_qr" }
            val expiry = qr.getLong("expiresAt")
            require(expiry > now && expiry <= now + MAX_TTL_MS) { "expired_or_invalid_qr" }
            val origin = qr.getString("origin")
            require(origin == expectedOrigin) { "qr_origin_mismatch" }
            // Local development over adb reverse OR exact build-pinned HTTPS
            // origin. Never trust a domain supplied only by the scanned QR.
            val address = URL(origin)
            val loopback = address.protocol == "http" &&
                address.host == "127.0.0.1" && address.port in 1024..65535
            val httpsWan = address.protocol == "https" &&
                address.host.matches(Regex("[A-Za-z0-9][A-Za-z0-9.-]*")) &&
                (address.port == -1 || address.port in 1024..65535)
            require((loopback || httpsWan) && address.userInfo == null &&
                address.path.isEmpty() && address.query == null && address.ref == null) {
                "invalid_staging_qr_origin"
            }
            return QrSession(origin, id, phoneToken, RemoteDtlsQrBinding(id, qr.getString("pairingKey")))
        }

        private fun decodeSecret(value: String): ByteArray {
            require(tokenPattern.matches(value)) { "invalid_qr_secret" }
            return Base64.getUrlDecoder().decode(value).also {
                require(it.size == 32) { "invalid_qr_secret" }
            }
        }

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

        fun fingerprint(sdp: String): String {
            require(sdp.length in 20..200000) { "invalid_dtls_sdp" }
            val fields = sdp.split('\n').map { it.trimEnd('\r') }
                .filter { it.startsWith("a=fingerprint:", ignoreCase = true) }
            require(fields.isNotEmpty()) { "missing_dtls_fingerprint" }
            val values = fields.map { field ->
                val match = fingerprintPattern.matchEntire(field)
                    ?: error("invalid_dtls_fingerprint")
                match.groupValues[1].uppercase(java.util.Locale.ROOT)
            }
            require(values.all { it == values.first() }) { "conflicting_dtls_fingerprints" }
            return values.first()
        }
    }

    private val keyBytes: ByteArray = decodeSecret(pairingKey)

    init { require(idPattern.matches(sessionId)) { "invalid_qr_session" } }

    data class VerifiedSdp(val sdpSha256: String, val fingerprint: String)

    private fun transcript(kind: String, sdp: String, offerSdpSha256: String?): Pair<VerifiedSdp, ByteArray> {
        require(kind == "offer" || kind == "answer") { "invalid_auth_role" }
        require(if (kind == "offer") offerSdpSha256 == null
            else offerSdpSha256 != null && hashPattern.matches(offerSdpSha256)) {
            "invalid_auth_transcript"
        }
        val fingerprint = fingerprint(sdp)
        val current = sha256(sdp.toByteArray(Charsets.UTF_8))
        val data = listOf(PURPOSE, sessionId, kind, fingerprint, current,
            offerSdpSha256 ?: "-").joinToString("\n").toByteArray(Charsets.UTF_8)
        return VerifiedSdp(current, fingerprint) to data
    }

    fun proof(kind: String, sdp: String, offerSdpSha256: String? = null): String {
        val (_, data) = transcript(kind, sdp, offerSdpSha256)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data))
    }

    fun verify(
        kind: String,
        sdp: String,
        receivedProof: String,
        offerSdpSha256: String? = null
    ): VerifiedSdp {
        require(tokenPattern.matches(receivedProof)) { "dtls_qr_auth_failed" }
        val (details, _) = transcript(kind, sdp, offerSdpSha256)
        val expected = Base64.getUrlDecoder().decode(proof(kind, sdp, offerSdpSha256))
        val received = Base64.getUrlDecoder().decode(receivedProof)
        require(MessageDigest.isEqual(expected, received)) { "dtls_qr_auth_failed" }
        return details
    }
}
