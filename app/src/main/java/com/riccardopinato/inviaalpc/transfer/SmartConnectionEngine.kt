package com.riccardopinato.inviaalpc.transfer

/**
 * Transport negotiation foundation. This policy NEVER opens sockets, starts
 * discovery, requests permissions or claims a working Windows connection.
 *
 * Only LAN HTTPS is wired to the current product. Other transports must
 * supply proof from an actual adapter before they can become payload paths.
 */
enum class SmartTransport {
    LAN_HTTPS,
    WIFI_DIRECT,
    WEBRTC_REMOTE,
    BLUETOOTH_LE,
    USB_BRIDGE
}

enum class TransportPurpose {
    PAYLOAD,
    DISCOVERY
}

enum class TransportReadiness {
    ADDRESS_AVAILABLE,
    HARDWARE_DETECTED,
    SETUP_REQUIRED,
    UNAVAILABLE
}

data class SmartConnectionSnapshot(
    val lanIp: String?,
    val defaultInternetValidated: Boolean,
    val defaultInternetMetered: Boolean,
    val vpnDetected: Boolean,
    val wifiDirectSupported: Boolean,
    val bluetoothLeSupported: Boolean
)

data class TransportAssessment(
    val transport: SmartTransport,
    val purpose: TransportPurpose,
    val readiness: TransportReadiness,
    val canStartSession: Boolean
)

/**
 * The status card is capability reporting, not connectivity verification.
 * In particular, LAN ADDRESS_AVAILABLE does not mean a PC has reached it.
 */
object SmartConnectionEngine {
    fun assess(snapshot: SmartConnectionSnapshot): List<TransportAssessment> =
        listOf(
            TransportAssessment(
                SmartTransport.LAN_HTTPS,
                TransportPurpose.PAYLOAD,
                if (snapshot.lanIp.isNullOrBlank()) {
                    TransportReadiness.UNAVAILABLE
                } else {
                    TransportReadiness.ADDRESS_AVAILABLE
                },
                canStartSession = !snapshot.lanIp.isNullOrBlank()
            ),
            TransportAssessment(
                SmartTransport.WIFI_DIRECT,
                TransportPurpose.PAYLOAD,
                if (snapshot.wifiDirectSupported) {
                    TransportReadiness.HARDWARE_DETECTED
                } else {
                    TransportReadiness.UNAVAILABLE
                },
                canStartSession = false // No authenticated peer or Windows adapter yet
            ),
            TransportAssessment(
                SmartTransport.WEBRTC_REMOTE,
                TransportPurpose.PAYLOAD,
                if (snapshot.defaultInternetValidated) {
                    TransportReadiness.SETUP_REQUIRED
                } else {
                    TransportReadiness.UNAVAILABLE
                },
                canStartSession = false // No signaling/peer identity/TURN configured
            ),
            TransportAssessment(
                SmartTransport.BLUETOOTH_LE,
                TransportPurpose.DISCOVERY,
                if (snapshot.bluetoothLeSupported) {
                    TransportReadiness.HARDWARE_DETECTED
                } else {
                    TransportReadiness.UNAVAILABLE
                },
                canStartSession = false // BLE must not be used for bulk payload
            ),
            TransportAssessment(
                SmartTransport.USB_BRIDGE,
                TransportPurpose.PAYLOAD,
                TransportReadiness.SETUP_REQUIRED,
                canStartSession = false // Optional Windows bridge not implemented
            )
        )
}

/**
 * Runtime proofs from authenticated, encrypted *live* adapters.
 * Multiple transports observed by Android are NOT by themselves verified
 * paths, and they may share the same underlying physical network.
 */
data class VerifiedTransferPath(
    val transport: SmartTransport,
    val pathId: String,
    val underlyingNetworkId: String,
    val sessionId: String,
    val peerIdentity: String,
    val live: Boolean,
    val authenticated: Boolean,
    val encrypted: Boolean,
    val metered: Boolean
)

data class TransferPathSelection(
    val paths: List<VerifiedTransferPath>
) {
    val isMultipath: Boolean get() = paths.size > 1
}

object SmartPathPolicy {
    private val priority = listOf(
        SmartTransport.LAN_HTTPS,
        SmartTransport.WIFI_DIRECT,
        SmartTransport.USB_BRIDGE,
        SmartTransport.WEBRTC_REMOTE
    )

    /**
     * Fail-closed. Never open a remote route without transport-level pairing.
     * Multipath requires an explicit user opt-in and two genuinely independent
     * transport adapters for the very same authenticated PC and session.
     *
     * Selection is a proposal for a future chunk scheduler, not a transfer.
     */
    fun select(
        sessionId: String,
        peerIdentity: String,
        availablePaths: List<VerifiedTransferPath>,
        allowMetered: Boolean = false,
        multipathOptIn: Boolean = false
    ): TransferPathSelection {
        if (sessionId.isBlank() || peerIdentity.isBlank()) {
            return TransferPathSelection(emptyList())
        }

        val valid = availablePaths
            .filter { path ->
                path.live &&
                    path.authenticated &&
                    path.encrypted &&
                    path.sessionId == sessionId &&
                    path.peerIdentity == peerIdentity &&
                    path.pathId.isNotBlank() &&
                    path.underlyingNetworkId.isNotBlank() &&
                    path.transport != SmartTransport.BLUETOOTH_LE &&
                    (!path.metered || allowMetered)
            }
            .distinctBy { it.pathId }
            .sortedWith(
                compareBy<VerifiedTransferPath> {
                    priority.indexOf(it.transport).let { rank ->
                        if (rank < 0) Int.MAX_VALUE else rank
                    }
                }.thenBy { it.pathId }
            )

        val first = valid.firstOrNull() ?: return TransferPathSelection(emptyList())

        if (!multipathOptIn) {
            return TransferPathSelection(listOf(first))
        }

        val independentSecond = valid.firstOrNull { candidate ->
            candidate.pathId != first.pathId &&
                candidate.transport != first.transport &&
                candidate.underlyingNetworkId != first.underlyingNetworkId
        }

        return TransferPathSelection(
            listOfNotNull(first, independentSecond)
        )
    }
}
