package com.riccardopinato.inviaalpc.transfer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class PrivateOverlayAddressPolicyTest {
    private fun addr(value: String) = InetAddress.getByName(value) as Inet4Address

    @Test fun recognizesExactTailscaleSharedAddressSpace() {
        assertTrue(PrivateOverlayAddressPolicy.isTailscaleRange(addr("100.64.0.1")))
        assertTrue(PrivateOverlayAddressPolicy.isTailscaleRange(addr("100.100.100.100")))
        assertTrue(PrivateOverlayAddressPolicy.isTailscaleRange(addr("100.127.255.254")))
    }

    @Test fun rejectsCellularCarrierAndPublicAddressesOutsideVpnSpace() {
        assertFalse(PrivateOverlayAddressPolicy.isTailscaleRange(addr("100.63.255.255")))
        assertFalse(PrivateOverlayAddressPolicy.isTailscaleRange(addr("100.128.0.1")))
        assertFalse(PrivateOverlayAddressPolicy.isTailscaleRange(addr("192.168.1.23")))
        assertFalse(PrivateOverlayAddressPolicy.isTailscaleRange(addr("10.0.0.10")))
        assertFalse(PrivateOverlayAddressPolicy.isTailscaleRange(addr("8.8.8.8")))
        assertFalse(PrivateOverlayAddressPolicy.isTailscaleRange(addr("127.0.0.1")))
    }
}
