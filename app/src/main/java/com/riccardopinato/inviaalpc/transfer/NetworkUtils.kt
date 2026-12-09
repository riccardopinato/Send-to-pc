package com.riccardopinato.inviaalpc.transfer

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address

/**
 * Finds an address usable by a nearby PC over LAN, or on an opted-in
 * Tailscale-style private VPN even when the underlying transport is cellular.
 * VPN-only selection is restricted to 100.64/10 to avoid publishing the
 * phone's mobile network CGNAT address.
 */
object NetworkUtils {

    fun findLanIpv4(context: Context): String? {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return findLanIpv4FromManager(manager)
    }

    fun findLanIpv4FromManager(manager: ConnectivityManager): String? {
        val network = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(network) ?: return null

        val localTransport =
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val privateVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (!localTransport && !privateVpn) return null

        val properties = manager.getLinkProperties(network) ?: return null
        return properties.linkAddresses
            .asSequence()
            .map { it.address }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { address ->
                !address.isLoopbackAddress && (
                    (privateVpn && PrivateOverlayAddressPolicy.isTailscaleRange(address)) ||
                    (localTransport && address.isSiteLocalAddress)
                )
            }
            ?.hostAddress
    }
}
