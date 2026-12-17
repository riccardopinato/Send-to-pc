package com.riccardopinato.inviaalpc.transfer

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Short, on-device test of the currently active local HTTPS server.
 *
 * This does not bypass TLS: the client accepts only the certificate whose
 * SHA-256 fingerprint is displayed in the current Android session. It sends
 * a harmless GET / without session tokens, files, PINs or credentials.
 *
 * A local PASS tests the Android socket/Keystore path. It does NOT prove that
 * a separate Windows PC can connect across Wi-Fi.
 */
object TlsHealthProbe {
    private val lastServerFailure = AtomicReference<String?>(null)

    fun recordServerFailure(error: Exception) {
        lastServerFailure.set(describe(error))
    }

    fun probe(session: TransferSession): String {
        // Preserve the error from the last PC attempt. It can differ
        // from the outcome of an on-device loopback check.
        val previousServerError = lastServerFailure.getAndSet(null)

        val expected = session.tlsFingerprintSha256
        val trustPinnedCertificate = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> =
                emptyArray()

            override fun checkClientTrusted(
                chain: Array<X509Certificate>,
                authType: String
            ) {
                throw CertificateException("Client certificate not permitted")
            }

            override fun checkServerTrusted(
                chain: Array<X509Certificate>,
                authType: String
            ) {
                val certificate = chain.firstOrNull()
                    ?: throw CertificateException("No server certificate")
                certificate.checkValidity()
                if (LocalTlsIdentity.sha256Fingerprint(certificate) != expected) {
                    throw CertificateException("Certificate fingerprint mismatch")
                }
            }
        }

        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trustPinnedCertificate), null)

        val results = listOf("TLSv1.2", "TLSv1.3").map { protocol ->
            try {
                (context.socketFactory.createSocket() as SSLSocket).use { client ->
                    client.connect(
                        InetSocketAddress(session.localIp, session.port),
                        3_000
                    )
                    client.soTimeout = 5_000
                    if (protocol !in client.supportedProtocols) {
                        return@map "$protocol: unsupported on this Android version"
                    }
                    client.enabledProtocols = arrayOf(protocol)
                    client.startHandshake()

                    // Drain the local server's response so the connection is
                    // closed promptly instead of occupying a transfer slot.
                    val request = (
                        "GET / HTTP/1.1\r\n" +
                            "Host: ${session.localIp}:${session.port}\r\n" +
                            "Connection: close\r\n\r\n"
                        )
                    client.outputStream.write(
                        request.toByteArray(StandardCharsets.US_ASCII)
                    )
                    client.outputStream.flush()
                    val firstLine = client.inputStream.bufferedReader().readLine()
                    "$protocol: OK (${client.session.cipherSuite}, " +
                        "${firstLine?.take(64) ?: "no HTTP response"})"
                }
            } catch (error: Exception) {
                "$protocol: FAILED (${describe(error)})"
            }
        }

        // This is a safe, abbreviated error summary, not a raw logcat dump.
        val duringProbeServerError = lastServerFailure.get()
        return buildString {
            appendLine("Send to PC — diagnostica HTTPS locale")
            appendLine("Endpoint locale: ${session.localIp}:${session.port}")
            appendLine("Protocollo Android: TLS 1.2 / TLS 1.3")
            results.forEach { appendLine(it) }
            append("Errore server prima del test: ")
            appendLine(previousServerError ?: "nessuno registrato")
            append("Errore server durante il test: ")
            appendLine(duringProbeServerError ?: "nessuno registrato")
            append("Nota: un PASS locale non certifica la rete del PC.")
        }
    }

    private fun describe(error: Throwable): String {
        val root = generateSequence(error) { cause ->
            cause.cause?.takeUnless { it === cause }
        }.last()
        val message = root.message
            ?.replace(Regex("/s/[A-Za-z0-9_-]+"), "/s/[redacted]")
            ?.replace(Regex("(?i)(pin|token)=\\S+"), "$1=[redacted]")
            ?.take(160)
            .orEmpty()
        return root.javaClass.simpleName + if (message.isBlank()) "" else ": $message"
    }
}
