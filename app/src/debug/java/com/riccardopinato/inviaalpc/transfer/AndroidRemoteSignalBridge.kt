package com.riccardopinato.inviaalpc.transfer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * DEBUG ONLY adapter for the exact in-memory PR #50 signaling contract.
 * Loopback traffic requires explicit adb reverse on the CI runner.
 * HTTPS/public deployments are deliberately not accepted at this stage.
 */
class AndroidRemoteSignalBridge(
    serverBase: String,
    private val sessionId: String,
    private val phoneToken: String
) {
    private val base: String

    init {
        val url = URL(serverBase)
        val loopback = url.protocol == "http" && url.host == "127.0.0.1" &&
            url.port in 1024..65535
        val pinnedWan = url.protocol == "https" &&
            com.riccardopinato.inviaalpc.BuildConfig.REMOTE_WAN_ORIGIN.isNotEmpty() &&
            serverBase == com.riccardopinato.inviaalpc.BuildConfig.REMOTE_WAN_ORIGIN
        require((loopback || pinnedWan) && url.userInfo == null &&
            url.path.trim('/') == "" && url.query == null && url.ref == null) {
            "Signaling must use explicit loopback or build-pinned HTTPS"
        }
        require(Regex("[A-Za-z0-9_-]{32}").matches(sessionId))
        require(Regex("[A-Za-z0-9_-]{43}").matches(phoneToken))
        base = serverBase + "/api/remote/" + sessionId
    }

    data class IceConfiguration(
        val servers: List<org.webrtc.PeerConnection.IceServer>,
        val relayOnly: Boolean
    )

    suspend fun fetchIceServers(): IceConfiguration = withContext(Dispatchers.IO) {
        if (base.startsWith("http://127.0.0.1:")) {
            return@withContext IceConfiguration(emptyList(), false)
        }
        val response = request("$base/ice", "GET", null)
        check(response.getInt("status") == 200) { "ICE configuration unavailable" }
        val config = response.getJSONObject("json")
        val policy = config.getString("iceTransportPolicy")
        require(policy == "relay" || policy == "all")
        require(config.getLong("expiresAt") > System.currentTimeMillis())
        val urls = config.getJSONArray("urls")
        require(urls.length() in 1..10)
        val addresses = buildList {
            for (i in 0 until urls.length()) {
                val u = urls.getString(i)
                if (policy == "all") {
                    require(u == "stun:stun.cloudflare.com:3478")
                } else {
                    require(u.matches(Regex("turns?:[a-zA-Z0-9][a-zA-Z0-9.:-]*(?:\\?transport=(?:tcp|udp))?")))
                }
                add(u)
            }
        }
        val iceServer = if (policy == "relay") {
            val username = config.getString("username")
            val credential = config.getString("credential")
            require(username.length in 10..200 && credential.length in 10..256)
            org.webrtc.PeerConnection.IceServer.builder(addresses)
                .setUsername(username).setPassword(credential).createIceServer()
        } else {
            // Do not accept secrets in the free STUN-only response.
            require(!config.has("username") && !config.has("credential"))
            org.webrtc.PeerConnection.IceServer.builder(addresses).createIceServer()
        }
        IceConfiguration(listOf(iceServer), policy == "relay")
    }

    data class Signal(val seq: Long, val kind: String, val payload: String)
    data class Batch(val cursor: Long, val messages: List<Signal>)

    suspend fun post(kind: String, payload: String): Unit = withContext(Dispatchers.IO) {
        require(kind in setOf("offer", "answer", "ice", "end"))
        require(payload.isNotEmpty() && payload.toByteArray().size <= 8192)
        val response = request(
            "$base/messages", "POST",
            JSONObject().put("kind", kind).put("payload", payload).toString()
        )
        check(response.getInt("status") == 202) { "Signaling refused $kind" }
    }

    suspend fun poll(after: Long): Batch = withContext(Dispatchers.IO) {
        require(after >= 0)
        val response = request("$base/messages?after=$after", "GET", null)
        check(response.getInt("status") == 200) { "Signaling polling refused" }
        val payload = response.getJSONObject("json")
        val messages = payload.getJSONArray("messages")
        val list = buildList {
            for (i in 0 until messages.length()) {
                val element = messages.getJSONObject(i)
                check(element.getString("from") == "browser") {
                    "Unexpected sender for Android phone role"
                }
                add(Signal(
                    seq = element.getLong("seq"),
                    kind = element.getString("kind"),
                    payload = element.getString("payload")
                ))
            }
        }
        Batch(payload.getLong("nextCursor"), list)
    }

    suspend fun closeSession(): Unit = withContext(Dispatchers.IO) {
        val response = request(base, "DELETE", null)
        check(response.getInt("status") == 200) { "Session revocation failed" }
    }

    private fun request(url: String, method: String, body: String?): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Authorization", "Bearer $phoneToken")
            connection.setRequestProperty("Cache-Control", "no-store")
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.doOutput = true
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val bounded = stream?.use { source ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (out.size() <= 65536) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            } ?: ByteArray(0)
            require(bounded.size <= 65536) { "Signaling response too large" }
            val json = JSONObject(String(bounded, Charsets.UTF_8))
            return JSONObject().put("status", status).put("json", json)
        } finally {
            connection.disconnect()
        }
    }
}
