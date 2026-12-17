package com.riccardopinato.inviaalpc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.riccardopinato.inviaalpc.transfer.SmartConnectionEngine
import com.riccardopinato.inviaalpc.transfer.SmartConnectivityInspector
import com.riccardopinato.inviaalpc.transfer.SmartTransport
import com.riccardopinato.inviaalpc.transfer.TransportReadiness

/**
 * Read-only feature inventory. This view cannot initiate Wi-Fi Direct, BLE,
 * remote WebRTC or USB pairing and does not request new Android permissions.
 * A local IP is not evidence that the remote PC is reachable.
 */
@Composable
internal fun SmartConnectionSettingsCard() {
    val context = LocalContext.current
    var snapshot by remember {
        mutableStateOf(SmartConnectivityInspector.snapshot(context))
    }
    val modes = SmartConnectionEngine.assess(snapshot)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = tr("smart_connection_title"),
                fontWeight = FontWeight.Bold
            )
            Text(
                text = tr("smart_connection_intro"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            modes.forEachIndexed { index, mode ->
                if (index > 0) HorizontalDivider()

                val nameKey = when (mode.transport) {
                    SmartTransport.LAN_HTTPS -> "smart_transport_lan"
                    SmartTransport.WIFI_DIRECT -> "smart_transport_direct"
                    SmartTransport.WEBRTC_REMOTE -> "smart_transport_remote"
                    SmartTransport.BLUETOOTH_LE -> "smart_transport_ble"
                    SmartTransport.USB_BRIDGE -> "smart_transport_usb"
                }
                val status = when (mode.readiness) {
                    TransportReadiness.ADDRESS_AVAILABLE ->
                        tr("smart_lan_address", snapshot.lanIp.orEmpty())
                    TransportReadiness.HARDWARE_DETECTED ->
                        tr("smart_hardware_only")
                    TransportReadiness.SETUP_REQUIRED ->
                        tr("smart_setup_required")
                    TransportReadiness.UNAVAILABLE ->
                        tr("smart_not_available")
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(nameKey.let { tr(it) }, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (snapshot.defaultInternetValidated) {
                Text(
                    text = tr(
                        if (snapshot.defaultInternetMetered) {
                            "smart_metered_internet"
                        } else {
                            "smart_internet_available"
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (snapshot.vpnDetected) {
                Text(
                    text = tr("smart_vpn_notice"),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Text(
                text = tr("smart_multipath_unavailable"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedButton(
                onClick = {
                    snapshot = SmartConnectivityInspector.snapshot(context)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(tr("smart_refresh"))
            }
        }
    }
}
