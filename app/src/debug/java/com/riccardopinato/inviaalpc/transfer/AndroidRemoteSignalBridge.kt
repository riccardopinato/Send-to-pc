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
        require(url.protocol == "http" && url.host == "127.0.0.1" &&
            url.port in 1024..65535 && url.path.trim('/') == "" &&
            url.query == null && url.ref == null) {
            "Only explicit adb-reversed loopback signaling is allowed in debug staging"
        }
        require(Regex("[A-Za-z0-9_-]{32}").matches(sessionId))
        require(Regex("[A-Za-z0-9_-]{43}").matches(phoneToken))
        base = "http://127.0.0.1:" + url.port + "/api/remote/" + sessionId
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
