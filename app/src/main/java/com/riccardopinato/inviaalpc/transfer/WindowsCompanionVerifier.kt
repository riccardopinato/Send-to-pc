package com.riccardopinato.inviaalpc.transfer

import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec

/**
 * Verifies possession of the Windows companion's QR-bound private key.
 * This is discovery/identity verification, NOT transfer authorization.
 * Caller must run off the main thread.
 */
object WindowsCompanionVerifier {
    data class Identity(val id: String, val name: String, val publicKey: ECPublicKey)
    private val idPattern = Regex("[0-9a-fA-F-]{36}")
    private val noncePattern = Regex("[A-Za-z0-9_-]{32,128}")

    fun parseIdentity(raw: String): Identity {
        require(raw.length <= 4096) { "QR too large" }
        val json = JSONObject(raw)
        require(json.optString("type") == "sendtopc-windows-identity")
        require(json.optInt("version") == 1)
        val id = json.getString("id")
        require(idPattern.matches(id))
        val encoded = json.getString("publicKeySpki")
        require(encoded.length <= 256)
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        val key = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(bytes)) as ECPublicKey
        require(key.params.curve.field.fieldSize == 256) { "Expected P-256" }
        return Identity(id, json.optString("name").take(64).ifBlank { "PC Windows" }, key)
    }

    /**
     * Explicit IP input avoids arbitrary LAN probing and SSRF via untrusted QR.
     * Refuse non-site-local or non-link-local addresses; no redirects.
     */
    /**
     * Requests a Windows consent dialog and opens the existing trusted-browser
     * HTTPS /connect page only after the user approves on the PC.
     * No PIN, bearer token, session key, file path, or contents are sent here.
     * This response means a consent request was queued, NOT connected.
     */
    fun requestTrustedBrowserOpen(
        identity: Identity,
        companionIp: String,
        phoneIp: String,
        phonePort: Int
    ): Boolean {
        require(phonePort in 1024..65535)
        require(phoneIp.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")))
        val phoneAddress = InetAddress.getByName(phoneIp)
        require(phoneAddress.isSiteLocalAddress || phoneAddress.isLinkLocalAddress)
        // Prevent a stale, replaced companion from accepting browser requests.
        if (!verifyAt(identity, companionIp)) return false
        val request = JSONObject()
            .put("phoneIp", phoneIp)
            .put("port", phonePort)
            .toString().toByteArray(Charsets.UTF_8)
        val conn = URL("http://$companionIp:8735/v1/open-browser").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.instanceFollowRedirects = false
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setFixedLengthStreamingMode(request.size)
            conn.outputStream.use { it.write(request) }
            return conn.responseCode == 202
        } finally {
            conn.disconnect()
        }
    }

    fun verifyAt(identity: Identity, ipv4: String, port: Int = 8735): Boolean {
        require(port in 1024..65535)
        require(ipv4.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")))
        val address = InetAddress.getByName(ipv4)
        require(address.isSiteLocalAddress || address.isLinkLocalAddress)
        val random = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val nonce = Base64.encodeToString(random, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        require(noncePattern.matches(nonce))
        val conn = URL("http://$ipv4:$port/v1/challenge").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.instanceFollowRedirects = false
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject().put("nonce", nonce).toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode != 200) return false
            val response = conn.inputStream.bufferedReader().use { it.readText().take(2049) }
            require(response.length <= 2048)
            val result = JSONObject(response)
            if (result.optString("type") != "sendtopc-windows-challenge" ||
                result.optInt("version") != 1 ||
                result.optString("id") != identity.id ||
                result.optString("nonce") != nonce) return false
            val sig = Base64.decode(result.getString("signatureDer"), Base64.DEFAULT)
            require(sig.size in 64..80)
            val message = "sendtopc-windows-identity-v1\n${identity.id}\n$nonce"
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(identity.publicKey)
            verifier.update(message.toByteArray(Charsets.UTF_8))
            return verifier.verify(sig)
        } finally {
            conn.disconnect()
        }
    }
}
