package com.riccardopinato.inviaalpc.transfer

import java.net.Inet4Address

/**
 * Selects Tailscale's shared-address-space IPv4 for a *verified Android VPN*
 * network. 100.64/10 alone is NOT evidence of a VPN: carrier CGNAT may use
 * the same range, so callers must check TRANSPORT_VPN before using it.
 */
object PrivateOverlayAddressPolicy {
    fun isTailscaleRange(address: Inet4Address): Boolean {
        val bytes = address.address
        return (bytes[0].toInt() and 0xff) == 100 &&
            (bytes[1].toInt() and 0xff) in 64..127
    }
}
