package com.riccardopinato.inviaalpc.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.security.KeyStore
import java.security.Signature
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Runs on Android (not the host JVM): exercises the actual AndroidKeyStore
 * private key and the TLS implementation used by the local transfer server.
 *
 * The client trusts ONLY the exact certificate identified by the fingerprint
 * from this test's server. Never use a trust-all manager for app traffic.
 */
@RunWith(AndroidJUnit4::class)
class LocalTlsHandshakeInstrumentedTest {

    @Test
    fun keystoreV3AllowsRawEcdsaTlsSignature() {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val identity = LocalTlsIdentity()
        val key = store.getKey("send_to_pc_local_tls_v3", null) as PrivateKey
        val certificate = store.getCertificate("send_to_pc_local_tls_v3") as X509Certificate
        assertEquals(
            identity.certificateFingerprintSha256,
            LocalTlsIdentity.sha256Fingerprint(certificate)
        )
        val challenge = ByteArray(32) { it.toByte() }
        val signature = Signature.getInstance("NONEwithECDSA").apply {
            initSign(key)
            update(challenge)
        }.sign()
        val verified = Signature.getInstance("NONEwithECDSA").apply {
            initVerify(certificate.publicKey)
            update(challenge)
        }.verify(signature)
        org.junit.Assert.assertTrue("Android Keystore raw ECDSA signature rejected", verified)
    }

    @Test
    fun keystoreCertificateRemainsStableAcrossIdentityReloads() {
        val first = LocalTlsIdentity()
        val second = LocalTlsIdentity()
        assertEquals(first.certificateFingerprintSha256, second.certificateFingerprintSha256)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val certificate = store.getCertificate("send_to_pc_local_tls_v3") as X509Certificate
        certificate.checkValidity()
        assertEquals("EC", certificate.publicKey.algorithm)
        assertEquals(first.certificateFingerprintSha256, LocalTlsIdentity.sha256Fingerprint(certificate))
    }

    @Test
    fun androidKeystoreCertificateCompletesTls13Handshake() =
        verifyHandshake("TLSv1.3")

    @Test
    fun androidKeystoreCertificateCompletesTls12Handshake() =
        verifyHandshake("TLSv1.2")

    private fun verifyHandshake(protocol: String) {
        val identity = LocalTlsIdentity()
        val expected = identity.certificateFingerprintSha256
        val executor = Executors.newSingleThreadExecutor()

        identity.createServerSocket("127.0.0.1", 0).use { server ->
            server.soTimeout = 8_000
            val accepted = executor.submit<String> {
                (server.accept() as SSLSocket).use { peer ->
                    peer.soTimeout = 8_000
                    peer.startHandshake()
                    peer.session.protocol
                }
            }

            try {
                val verifier = object : X509TrustManager {
                    override fun getAcceptedIssuers(): Array<X509Certificate> =
                        emptyArray()

                    override fun checkClientTrusted(
                        chain: Array<X509Certificate>,
                        authType: String
                    ) {
                        throw CertificateException("Client certificates not supported")
                    }

                    override fun checkServerTrusted(
                        chain: Array<X509Certificate>,
                        authType: String
                    ) {
                        val certificate = chain.firstOrNull()
                            ?: throw CertificateException("Missing server certificate")
                        if (LocalTlsIdentity.sha256Fingerprint(certificate) != expected) {
                            throw CertificateException("TLS identity fingerprint mismatch")
                        }
                    }
                }
                val context = SSLContext.getInstance("TLS")
                context.init(null, arrayOf(verifier), null)
                (context.socketFactory.createSocket(
                    InetAddress.getByName("127.0.0.1"),
                    server.localPort
                ) as SSLSocket).use { client ->
                    client.soTimeout = 8_000
                    org.junit.Assert.assertTrue(
                        "Missing $protocol on Android emulator",
                        protocol in client.supportedProtocols
                    )
                    client.enabledProtocols = arrayOf(protocol)
                    client.startHandshake()
                    assertEquals(protocol, client.session.protocol)
                    val chain = client.session.peerCertificates
                    assertEquals(
                        expected,
                        LocalTlsIdentity.sha256Fingerprint(
                            chain.first() as X509Certificate
                        )
                    )
                }
                assertEquals(protocol, accepted.get(8, TimeUnit.SECONDS))
            } finally {
                executor.shutdownNow()
            }
        }
    }
}
