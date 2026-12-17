package com.riccardopinato.inviaalpc.transfer

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Read-only connectivity inventory with the permissions already declared by
 * Send to PC (ACCESS_NETWORK_STATE). No Bluetooth scanning, WifiP2pManager
 * calls, pairing, wake locks, network requests or background polling.
 */
object SmartConnectivityInspector {
    fun snapshot(context: Context): SmartConnectionSnapshot {
        val connectivity = context.getSystemService(
            ConnectivityManager::class.java
        )
        val capabilities = runCatching {
            connectivity.activeNetwork?.let { active ->
                connectivity.getNetworkCapabilities(active)
            }
        }.getOrNull()

        val pm = context.packageManager

        return SmartConnectionSnapshot(
            lanIp = NetworkUtils.findLanIpv4(context),
            defaultInternetValidated = capabilities?.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED
            ) == true,
            defaultInternetMetered = capabilities?.let {
                !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            } ?: false,
            vpnDetected = capabilities?.hasTransport(
                NetworkCapabilities.TRANSPORT_VPN
            ) == true,
            wifiDirectSupported = pm.hasSystemFeature(
                PackageManager.FEATURE_WIFI_DIRECT
            ),
            bluetoothLeSupported = pm.hasSystemFeature(
                PackageManager.FEATURE_BLUETOOTH_LE
            )
        )
    }
}
