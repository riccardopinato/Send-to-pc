package com.riccardopinato.inviaalpc.transfer

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sends ONLY an encrypted session URL + certificate fingerprint through
 * the configured HTTPS pairing service. File payloads and PIN stay on LAN.
 * Never accept a QR-selected origin as an arbitrary network endpoint.
 */
object PcQrPairingClient {
    private val random = SecureRandom()

    fun complete(
        scannedPayload: String,
        expectedOrigin: String,
        session: TransferSession
    ) {
        val serviceOrigin = URI(expectedOrigin)
        require(
            serviceOrigin.scheme.equals("https", ignoreCase = true) &&
                !serviceOrigin.host.isNullOrBlank() &&
                serviceOrigin.rawUserInfo == null &&
                serviceOrigin.rawQuery == null &&
                serviceOrigin.rawFragment == null &&
                (serviceOrigin.rawPath.isNullOrEmpty() || serviceOrigin.rawPath == "/")
        ) {
            "Pairing must use a pinned HTTPS origin, without path or query"
        }
        val origin = serviceOrigin.toString().trimEnd('/')
        val payload = JSONObject(scannedPayload)
        require(payload.getInt("v") == 1) { "Unsupported QR version" }
        val scannedOrigin = payload.getString("origin").trimEnd('/')
        require(scannedOrigin == origin) {
            "QR code was not issued by the configured pairing service"
        }
        val id = payload.getString("id")
        require(id.matches(Regex("[A-Za-z0-9_-]{32}"))) {
            "Invalid pairing identifier"
        }
        val publicKeyBytes = Base64.getUrlDecoder()
            .decode(payload.getString("pub"))
        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(publicKeyBytes)
        )
        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), random)
        }.generateKeyPair()

        val agreement = KeyAgreement.getInstance("ECDH").apply {
            init(keyPair.private)
            doPhase(publicKey, true)
        }
        val shared = agreement.generateSecret()
        val key = hkdfSha256(
            shared,
            id.toByteArray(StandardCharsets.UTF_8),
            "send-to-pc-pair-v1".toByteArray(StandardCharsets.UTF_8)
        )
        val iv = ByteArray(12).also(random::nextBytes)
        val message = JSONObject().apply {
            put("url", session.url)
            put("fingerprint", session.tlsFingerprintSha256)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv)
            )
            updateAAD(id.toByteArray(StandardCharsets.UTF_8))
        }
        val encrypted = cipher.doFinal(message)
        val envelope = JSONObject().apply {
            put("ephemeralPublicKey", b64url(keyPair.public.encoded))
            put("iv", b64url(iv))
            put("ciphertext", b64url(encrypted))
        }.toString()

        // The only permitted destination is an exact, pinned HTTPS origin.
        val url = URL("$origin/api/pair/$id/complete")
        val connection = url.openConnection() as HttpURLConnection
        try {
            // A redirect could move even the encrypted envelope to an
            // attacker-controlled origin. This pairing API never redirects.
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Cache-Control", "no-store")
            connection.outputStream.use {
                it.write(envelope.toByteArray(StandardCharsets.UTF_8))
            }
            check(connection.responseCode == 202) {
                "Pairing service rejected the request (HTTP ${connection.responseCode})"
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun hkdfSha256(secret: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val extract = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(salt, "HmacSHA256"))
        }.doFinal(secret)
        return Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(extract, "HmacSHA256"))
        }.doFinal(info + byteArrayOf(1))
    }
}
