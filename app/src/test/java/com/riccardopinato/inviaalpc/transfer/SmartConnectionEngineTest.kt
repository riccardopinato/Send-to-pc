package com.riccardopinato.inviaalpc.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartConnectionEngineTest {
    private fun snapshot(
        lanIp: String? = "192.168.1.12",
        internetValidated: Boolean = true,
        wifiDirect: Boolean = true,
        bluetoothLe: Boolean = true
    ) = SmartConnectionSnapshot(
        lanIp = lanIp,
        defaultInternetValidated = internetValidated,
        defaultInternetMetered = false,
        vpnDetected = false,
        wifiDirectSupported = wifiDirect,
        bluetoothLeSupported = bluetoothLe
    )

    private fun verified(
        transport: SmartTransport,
        id: String,
        network: String,
        session: String = "current-session",
        peer: String = "trusted-pc",
        live: Boolean = true,
        authenticated: Boolean = true,
        encrypted: Boolean = true,
        metered: Boolean = false
    ) = VerifiedTransferPath(
        transport, id, network, session, peer,
        live, authenticated, encrypted, metered
    )

    private fun choose(
        vararg candidates: VerifiedTransferPath,
        allowMetered: Boolean = false,
        multipath: Boolean = false
    ) = SmartPathPolicy.select(
        sessionId = "current-session",
        peerIdentity = "trusted-pc",
        availablePaths = candidates.toList(),
        allowMetered = allowMetered,
        multipathOptIn = multipath
    )

    @Test
    fun lanAddressIsNotMisrepresentedAsPairedPeer() {
        val lan = SmartConnectionEngine.assess(snapshot()).first()
        assertEquals(SmartTransport.LAN_HTTPS, lan.transport)
        assertEquals(TransportReadiness.ADDRESS_AVAILABLE, lan.readiness)
        assertTrue(lan.canStartSession)
    }

    @Test
    fun absentLanAddressDisablesLocalSession() {
        val lan = SmartConnectionEngine.assess(snapshot(lanIp = null)).first()
        assertEquals(TransportReadiness.UNAVAILABLE, lan.readiness)
        assertFalse(lan.canStartSession)
    }

    @Test
    fun remoteInternetDoesNotSilentlyEnableRemoteTransfer() {
        val remote = SmartConnectionEngine.assess(snapshot())
            .first { it.transport == SmartTransport.WEBRTC_REMOTE }
        assertEquals(TransportReadiness.SETUP_REQUIRED, remote.readiness)
        assertFalse(remote.canStartSession)
    }

    @Test
    fun withoutValidatedInternetRemoteIsUnavailable() {
        val remote = SmartConnectionEngine.assess(
            snapshot(internetValidated = false)
        ).first { it.transport == SmartTransport.WEBRTC_REMOTE }
        assertEquals(TransportReadiness.UNAVAILABLE, remote.readiness)
    }

    @Test
    fun wifiDirectHardwareDoesNotProveWindowsConnectivity() {
        val direct = SmartConnectionEngine.assess(snapshot())
            .first { it.transport == SmartTransport.WIFI_DIRECT }
        assertEquals(TransportReadiness.HARDWARE_DETECTED, direct.readiness)
        assertFalse(direct.canStartSession)
    }

    @Test
    fun bleIsDiscoveryOnlyAndNeverAdvertisedForPayloads() {
        val ble = SmartConnectionEngine.assess(snapshot())
            .first { it.transport == SmartTransport.BLUETOOTH_LE }
        assertEquals(TransportPurpose.DISCOVERY, ble.purpose)
        assertFalse(ble.canStartSession)
    }

    @Test
    fun unavailableHardwareNotClaimedAsAvailable() {
        val modes = SmartConnectionEngine.assess(
            snapshot(wifiDirect = false, bluetoothLe = false)
        )
        assertEquals(
            TransportReadiness.UNAVAILABLE,
            modes.first { it.transport == SmartTransport.WIFI_DIRECT }.readiness
        )
        assertEquals(
            TransportReadiness.UNAVAILABLE,
            modes.first { it.transport == SmartTransport.BLUETOOTH_LE }.readiness
        )
    }

    @Test
    fun noPathsAreSelectedWithoutSessionOrPeer() {
        val path = verified(SmartTransport.LAN_HTTPS, "lan", "wifi")
        assertTrue(
            SmartPathPolicy.select("", "trusted-pc", listOf(path)).paths.isEmpty()
        )
        assertTrue(
            SmartPathPolicy.select("current-session", "", listOf(path)).paths.isEmpty()
        )
    }

    @Test
    fun rejectsUnverifiedOrUnencryptedPathsAndOldSessions() {
        val candidates = listOf(
            verified(SmartTransport.LAN_HTTPS, "a", "1", live = false),
            verified(SmartTransport.LAN_HTTPS, "b", "2", authenticated = false),
            verified(SmartTransport.LAN_HTTPS, "c", "3", encrypted = false),
            verified(SmartTransport.LAN_HTTPS, "d", "4", session = "old-session"),
            verified(SmartTransport.LAN_HTTPS, "e", "5", peer = "unknown-pc")
        )
        assertTrue(
            SmartPathPolicy.select("current-session", "trusted-pc", candidates)
                .paths.isEmpty()
        )
    }

    @Test
    fun bluetoothNeverBecomesBulkDataEvenIfCallerClaimsAuthenticated() {
        val ble = verified(SmartTransport.BLUETOOTH_LE, "ble", "bluetooth")
        assertTrue(choose(ble).paths.isEmpty())
    }

    @Test
    fun lanWinsOverVerifiedRemoteWhenBothAvailable() {
        val lan = verified(SmartTransport.LAN_HTTPS, "lan", "wifi")
        val remote = verified(SmartTransport.WEBRTC_REMOTE, "remote", "cellular")
        val result = choose(remote, lan)
        assertEquals(listOf(lan), result.paths)
        assertFalse(result.isMultipath)
    }

    @Test
    fun meteredRouteNeedsExplicitConsent() {
        val remote = verified(
            SmartTransport.WEBRTC_REMOTE, "remote", "cellular",
            metered = true
        )
        assertTrue(choose(remote).paths.isEmpty())
        assertEquals(
            listOf(remote),
            choose(remote, allowMetered = true).paths
        )
    }

    @Test
    fun multipathRequiresExplicitOptInAndIndependentNetworks() {
        val wifi = verified(SmartTransport.LAN_HTTPS, "local", "wifi")
        val cellular = verified(SmartTransport.WEBRTC_REMOTE, "remote", "cellular")
        assertEquals(1, choose(wifi, cellular).paths.size)
        val result = choose(wifi, cellular, multipath = true)
        assertEquals(listOf(wifi, cellular), result.paths)
        assertTrue(result.isMultipath)
    }

    @Test
    fun twoTransportsOnSamePhysicalNetworkCannotBeMultipath() {
        val lan = verified(SmartTransport.LAN_HTTPS, "lan", "wlan0")
        val direct = verified(SmartTransport.WIFI_DIRECT, "direct", "wlan0")
        assertEquals(
            listOf(lan),
            choose(lan, direct, multipath = true).paths
        )
    }

    @Test
    fun duplicateRouteIdsDoNotCountAsSeparateConnections() {
        val a = verified(SmartTransport.LAN_HTTPS, "dup", "wlan0")
        val b = verified(SmartTransport.WEBRTC_REMOTE, "dup", "cell0")
        assertEquals(1, choose(a, b, multipath = true).paths.size)
    }

    @Test
    fun meteredSecondPathRemainsForbiddenUntilConsent() {
        val lan = verified(SmartTransport.LAN_HTTPS, "lan", "wifi")
        val cellular = verified(
            SmartTransport.WEBRTC_REMOTE, "remote", "cellular", metered = true
        )
        assertEquals(1, choose(lan, cellular, multipath = true).paths.size)
        assertEquals(
            2,
            choose(lan, cellular, multipath = true, allowMetered = true).paths.size
        )
    }

    @Test
    fun deterministicRouteSelectionIsIndependentOfDiscoveryOrdering() {
        val lan = verified(SmartTransport.LAN_HTTPS, "lan", "wifi")
        val direct = verified(SmartTransport.WIFI_DIRECT, "direct", "wfd")
        val remote = verified(SmartTransport.WEBRTC_REMOTE, "remote", "cell")
        assertEquals(
            choose(lan, direct, remote, multipath = true),
            choose(remote, lan, direct, multipath = true)
        )
    }
}
