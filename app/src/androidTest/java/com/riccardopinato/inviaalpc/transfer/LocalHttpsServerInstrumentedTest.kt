package com.riccardopinato.inviaalpc.transfer

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Unlike a bare SSLServerSocket test, this executes the real app server/router,
 * local certificate and Quick Connect flow on an Android emulator. All traffic
 * stays on 127.0.0.1; no content is transferred and no external host is used.
 */
@RunWith(AndroidJUnit4::class)
class LocalHttpsServerInstrumentedTest {
    @Test
    fun quickConnectAndBrowserRoutesUseRealHttpsServer() {
        val context: Context = InstrumentationRegistry
            .getInstrumentation().targetContext
        TransferRuntime.initialize(context)
        val sessionManager = TransferSessionManager(context)
        val server = LocalTransferServer(context, sessionManager)
        val port = server.start("127.0.0.1")
        try {
            val session = sessionManager.create(
                localIp = "127.0.0.1",
                port = port,
                tlsFingerprintSha256 = server.certificateFingerprintSha256,
                sharedItems = emptyList(),
                sharedText = null,
                sharedLink = null
            )
            val root = request(port, session.tlsFingerprintSha256, "GET", "/")
            assertTrue(root.startsWith("HTTP/1.1 200 "))
            assertTrue(root.contains("Cache-Control: no-store"))
            assertTrue(root.contains("X-Frame-Options: DENY"))
            assertTrue(root.contains("quick-auth"))

            val unauthorized = request(
                port, session.tlsFingerprintSha256, "GET",
                "/download/${session.token}/missing"
            )
            assertTrue(unauthorized.startsWith("HTTP/1.1 401 "))

            val wrongBody = "code=WRONGBAD"
            val wrong = request(
                port, session.tlsFingerprintSha256,
                "POST", "/quick-auth", wrongBody
            )
            assertTrue(wrong.startsWith("HTTP/1.1 401 "))

            val okBody = "code=${session.quickCode}"
            val authenticated = request(
                port, session.tlsFingerprintSha256,
                "POST", "/quick-auth", okBody
            )
            assertTrue(authenticated.startsWith("HTTP/1.1 303 "))
            assertTrue(authenticated.contains("Location: /s/${session.token}"))
            val cookie = authenticated.lineSequence()
                .firstOrNull { it.startsWith("Set-Cookie: sid=") }
                ?: error("No secure session cookie after Quick Connect")
            assertTrue(cookie.contains("; Secure; HttpOnly; SameSite=Strict"))
            val sidCookie = cookie.substringAfter("Set-Cookie: ")
                .substringBefore(";")

            val dashboard = request(
                port, session.tlsFingerprintSha256,
                "GET", "/s/${session.token}", cookie = sidCookie
            )
            assertTrue(dashboard.startsWith("HTTP/1.1 200 "))
            assertFalse(dashboard.contains("error\":\"authentication_required"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun rejectsMisdirectedHostOverHttps() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        TransferRuntime.initialize(context)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        try {
            manager.create(
                localIp = "127.0.0.1", port = port,
                tlsFingerprintSha256 = server.certificateFingerprintSha256,
                sharedItems = emptyList(), sharedText = null, sharedLink = null
            )
            val response = request(
                port, server.certificateFingerprintSha256,
                "GET", "/", host = "attacker.example"
            )
            assertTrue("Expected 421, got: ${response.take(120)}",
                response.startsWith("HTTP/1.1 421 "))
        } finally {
            server.stop()
        }
    }

    @Test
    fun returnsServiceUnavailableWhenThereIsNoActiveSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        TransferRuntime.initialize(context)
        val server = LocalTransferServer(context, TransferSessionManager(context))
        val port = server.start("127.0.0.1")
        try {
            val response = request(port, server.certificateFingerprintSha256, "GET", "/")
            assertTrue("Expected 503, got: ${response.take(120)}",
                response.startsWith("HTTP/1.1 503 "))
            assertTrue(request(port, server.certificateFingerprintSha256, "GET", "/connect")
                .startsWith("HTTP/1.1 503 "))
        } finally {
            server.stop()
        }
    }

    @Test
    fun rejectsCrossSiteQuickConnectPostBeforeAuthentication() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        TransferRuntime.initialize(context)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        try {
            val session = manager.create(
                localIp = "127.0.0.1", port = port,
                tlsFingerprintSha256 = server.certificateFingerprintSha256,
                sharedItems = emptyList(), sharedText = null, sharedLink = null
            )
            val response = request(
                port, session.tlsFingerprintSha256,
                "POST", "/quick-auth",
                body = "code=${session.quickCode}",
                fetchSite = "cross-site"
            )
            assertTrue("Expected 403, got: ${response.take(120)}",
                response.startsWith("HTTP/1.1 403 "))
        } finally {
            server.stop()
        }
    }

    @Test
    fun returnsGoneForExpiredSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        TransferRuntime.initialize(context)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        try {
            manager.create(
                localIp = "127.0.0.1", port = port,
                tlsFingerprintSha256 = server.certificateFingerprintSha256,
                sharedItems = emptyList(), sharedText = null, sharedLink = null,
                lifetimeMillis = -1000L
            )
            val response = request(port, server.certificateFingerprintSha256, "GET", "/connect")
            assertTrue("Expected 410, got: ${response.take(120)}",
                response.startsWith("HTTP/1.1 410 "))
        } finally {
            server.stop()
        }
    }


    @Test
    fun reconnectBookmarkRotatesTrustedPcAndNeverCarriesAnOldBrowserSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        TransferRuntime.initialize(context)
        val store = TransferRuntime.trustedDeviceStore
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        val fingerprint = server.certificateFingerprintSha256
        var trustedId: String? = null

        fun cookie(response: String, name: String): String {
            val value = response.lineSequence()
                .firstOrNull { it.startsWith("Set-Cookie: $name=") }
                ?: error("No $name cookie")
            assertTrue(value.contains("; Path=/; Secure; HttpOnly; SameSite=Strict"))
            return value.removePrefix("Set-Cookie: ").substringBefore(';')
        }

        fun newSession() = manager.create(
            "127.0.0.1", port, fingerprint, emptyList(), null, null
        )

        fun assertQuickConnect(response: String, session: TransferSession) {
            assertTrue(response.startsWith("HTTP/1.1 200 "))
            assertTrue(response.contains("action=\"/quick-auth\""))
            assertTrue(response.contains("Cache-Control: no-store"))
            assertFalse(response.contains(session.token))
            assertFalse(response.contains("Set-Cookie: sid="))
        }

        try {
            val first = newSession()
            assertEquals("https://127.0.0.1:$port/connect", first.reconnectUrl)
            assertQuickConnect(request(port, fingerprint, "GET", "/connect"), first)
            val login = request(port, fingerprint, "POST", "/quick-auth",
                body = "code=${first.quickCode}")
            val firstSid = cookie(login, "sid")

            val saved = request(port, fingerprint, "POST", "/trust/${first.token}",
                body = "name=LAN-qa-${UUID.randomUUID()}", cookie = firstSid)
            assertTrue(saved.startsWith("HTTP/1.1 200 "))
            trustedId = JSONObject(saved.substringAfter("\r\n\r\n")).getString("id")
            val remembered = cookie(saved, "trusted_pc")

            val second = newSession()
            assertEquals(first.reconnectUrl, second.reconnectUrl)
            assertQuickConnect(request(port, fingerprint, "GET", "/connect", cookie = firstSid), second)
            val resumed = request(port, fingerprint, "GET", "/connect",
                cookie = "$firstSid; $remembered")
            assertTrue(resumed.startsWith("HTTP/1.1 303 "))
            assertTrue(resumed.contains("Location: /s/${second.token}"))
            val secondSid = cookie(resumed, "sid")
            val rotated = cookie(resumed, "trusted_pc")
            assertFalse(secondSid == firstSid)
            assertFalse(rotated == remembered)

            val dashboard = request(port, fingerprint, "GET", "/s/${second.token}", cookie = secondSid)
            assertTrue(dashboard.contains("id=\"reconnectAddress\""))
            assertTrue(dashboard.contains("value=\"${second.reconnectUrl}\""))
            assertQuickConnect(request(port, fingerprint, "GET", "/connect", cookie = remembered), second)

            store.remove(requireNotNull(trustedId))
            val third = newSession()
            assertQuickConnect(request(port, fingerprint, "GET", "/connect",
                cookie = "$secondSid; $rotated"), third)
            assertEquals(TransferStatus.WAITING, manager.session.value?.status)
            val pairedAgain = request(port, fingerprint, "POST", "/quick-auth",
                body = "code=${third.quickCode}")
            assertTrue(pairedAgain.startsWith("HTTP/1.1 303 "))
        } finally {
            trustedId?.let(store::remove)
            server.stop()
        }
    }

    @Test
    fun stopClosesAcceptedTlsReadsAndAllowsFreshSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        TransferRuntime.initialize(context)
        val manager = TransferSessionManager(context)
        val server = LocalTransferServer(context, manager)
        val port = server.start("127.0.0.1")
        val fingerprint = server.certificateFingerprintSha256
        val source = manager.create("127.0.0.1", port, fingerprint, emptyList(), null, null)
        try {
            val login = request(port, fingerprint, "POST", "/quick-auth", body = "code=${source.quickCode}")
            val sid = login.lineSequence().first { it.startsWith("Set-Cookie: sid=") }
                .removePrefix("Set-Cookie: ").substringBefore(';')
            val historyBefore = manager.history.value
            connect(port, fingerprint).use { pendingHeader ->
                connect(port, fingerprint).use { pendingBody ->
                    pendingHeader.outputStream.write("GET /connect HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n".toByteArray(StandardCharsets.UTF_8))
                    pendingHeader.outputStream.flush()
                    val payload = "type=text&value=never-completed"
                    val prefix = "POST /content/${source.token} HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nCookie: $sid\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: ${payload.toByteArray(StandardCharsets.UTF_8).size}\r\n\r\ntype=text&value=partial"
                    pendingBody.outputStream.write(prefix.toByteArray(StandardCharsets.UTF_8))
                    pendingBody.outputStream.flush()
                    server.stop()
                    for (socket in listOf(pendingHeader, pendingBody)) {
                        socket.soTimeout = 2_000
                        val closed = try {
                            socket.inputStream.read() == -1
                        } catch (_: SocketTimeoutException) {
                            false
                        } catch (_: SocketException) {
                            true
                        } catch (_: SSLException) {
                            true
                        }
                        assertTrue("Accepted TLS connection must close on stop", closed)
                    }
                    assertEquals(historyBefore, manager.history.value)
                }
            }
            val newPort = server.start("127.0.0.1")
            val fresh = manager.create("127.0.0.1", newPort, fingerprint, emptyList(), null, null)
            assertFalse(source.id == fresh.id)
            val freshLogin = request(newPort, fingerprint, "POST", "/quick-auth", body = "code=${fresh.quickCode}")
            assertTrue(freshLogin.startsWith("HTTP/1.1 303 "))
            assertTrue(freshLogin.contains("Location: /s/${fresh.token}"))
        } finally {
            server.stop()
        }
    }

    private fun connect(port: Int, fingerprint: String): SSLSocket {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> =
                emptyArray()

            override fun checkClientTrusted(
                chain: Array<X509Certificate>,
                authType: String
            ) = throw CertificateException("Client certificates not supported")

            override fun checkServerTrusted(
                chain: Array<X509Certificate>,
                authType: String
            ) {
                val cert = chain.firstOrNull()
                    ?: throw CertificateException("Missing server certificate")
                cert.checkValidity()
                if (LocalTlsIdentity.sha256Fingerprint(cert) != fingerprint) {
                    throw CertificateException("Wrong local certificate fingerprint")
                }
            }
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trust), null)
        val client = context.socketFactory.createSocket() as SSLSocket
        try {
            client.soTimeout = 12_000
            client.connect(InetSocketAddress("127.0.0.1", port), 5_000)
            client.enabledProtocols = arrayOf("TLSv1.2")
            client.startHandshake()
            return client
        } catch (error: Exception) {
            runCatching { client.close() }
            throw error
        }
    }

    private fun request(
        port: Int,
        fingerprint: String,
        method: String,
        path: String,
        body: String? = null,
        cookie: String? = null,
        host: String? = null,
        fetchSite: String? = null
    ): String {
        connect(port, fingerprint).use { client ->
            val payload = body.orEmpty().toByteArray(StandardCharsets.UTF_8)
            val headers = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: ${host ?: "127.0.0.1:$port"}\r\n")
                append("Connection: close\r\n")
                if (cookie != null) append("Cookie: $cookie\r\n")
                if (fetchSite != null) append("Sec-Fetch-Site: $fetchSite\r\n")
                if (body != null) {
                    append("Content-Type: application/x-www-form-urlencoded\r\n")
                    append("Content-Length: ${payload.size}\r\n")
                }
                append("\r\n")
            }
            client.outputStream.write(headers.toByteArray(StandardCharsets.UTF_8))
            if (body != null) client.outputStream.write(payload)
            client.outputStream.flush()
            return client.inputStream.bufferedReader().readText()
        }
    }
}
