package com.riccardopinato.inviaalpc.transfer

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom

/**
 * LAN-only UDP discovery. Discovery packets are UNTRUSTED hints; the caller
 * must verify a fresh signed challenge before accepting any returned host.
 */
object WindowsCompanionDiscovery {
    private const val PORT = 8736
    private const val PREFIX = "SENDTOPC_DISCOVER_V1 "
    private const val REPLY = "SENDTOPC_HERE_V1 "

    suspend fun discover(identity: WindowsCompanionVerifier.Identity): String? =
        withContext(Dispatchers.IO) {
            val nonce = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val nonceText = Base64.encodeToString(nonce, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            val payload = (PREFIX + identity.id + " " + nonceText).toByteArray(Charsets.US_ASCII)
            val targets = mutableSetOf("255.255.255.255")
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                iface.interfaceAddresses.mapNotNullTo(targets) {
                    (it.broadcast as? Inet4Address)?.hostAddress
                }
            }
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 700
                targets.forEach { target ->
                    runCatching {
                        socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(target), PORT))
                    }
                }
                val deadline = System.currentTimeMillis() + 5000
                val response = ByteArray(512)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(response, response.size)
                    try {
                        socket.receive(packet)
                        val message = String(packet.data, packet.offset, packet.length, Charsets.US_ASCII)
                        if (message == REPLY + identity.id + " " + nonceText) {
                            val ip = packet.address.hostAddress
                            if (packet.address is Inet4Address &&
                                (packet.address.isSiteLocalAddress || packet.address.isLinkLocalAddress) &&
                                WindowsCompanionVerifier.verifyAt(identity, ip)) {
                                return@withContext ip
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // Continue until the discovery deadline.
                    } catch (_: Exception) {
                        // Untrusted peers cannot abort discovery.
                    }
                }
                null
            }
        }
}
