package com.riccardopinato.inviaalpc.transfer

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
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
            val response = request(port, server.certificateFingerprintSha256, "GET", "/")
            assertTrue("Expected 410, got: ${response.take(120)}",
                response.startsWith("HTTP/1.1 410 "))
        } finally {
            server.stop()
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
        (context.socketFactory.createSocket() as SSLSocket).use { client ->
            client.soTimeout = 12_000
            client.connect(InetSocketAddress("127.0.0.1", port), 5_000)
            client.enabledProtocols = arrayOf("TLSv1.2")
            client.startHandshake()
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
