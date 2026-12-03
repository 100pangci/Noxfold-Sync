package com.nutomic.syncthingandroid.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build

/**
 * Returns information about the currently connected Wi-Fi network, or null when no
 * Wi-Fi network is connected.
 *
 * API 29 deprecated [WifiManager.getConnectionInfo] in favour of the transport info of
 * the active [android.net.Network], which also avoids reporting a stale connection.
 */
@Suppress("DEPRECATION") // connectionInfo/getAllNetworks: one-shot reads, no callback fits.
fun getCurrentWifiInfo(context: Context): WifiInfo? {
    val appContext = context.applicationContext
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return wifiManager?.connectionInfo
    }

    val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return null

    // The active network is the one that actually carries traffic.
    val activeCapabilities = connectivityManager.activeNetwork
        ?.let { connectivityManager.getNetworkCapabilities(it) }
    (activeCapabilities?.transportInfo as? WifiInfo)?.let { return it }

    // The active network may be a VPN or mobile data while Wi-Fi is still connected.
    // Look for the Wi-Fi network the device is associated with: prefer the one that is
    // validated (it carries traffic). If several unvalidated Wi-Fi networks exist, the
    // current one cannot be determined synchronously; return null instead of guessing.
    // getAllNetworks is deprecated in favour of NetworkCallbacks, which do not fit a
    // synchronous check.
    val wifiInfos = connectivityManager.allNetworks.mapNotNull { network ->
        val capabilities = connectivityManager.getNetworkCapabilities(network)
            ?: return@mapNotNull null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return@mapNotNull null
        }
        val info = capabilities.transportInfo as? WifiInfo ?: return@mapNotNull null
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) to info
    }
    return wifiInfos.firstOrNull { it.first }?.second ?: wifiInfos.singleOrNull()?.second
}
