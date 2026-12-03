package com.nutomic.syncthingandroid.util

import android.content.Context
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager

/**
 * Returns information about the current Wi-Fi connection, or null when the Wi-Fi
 * service is unavailable.
 *
 * Keep using [WifiManager.getConnectionInfo] for this synchronous lookup: on Android 12+
 * [android.net.ConnectivityManager.getNetworkCapabilities] can redact the location-sensitive
 * SSID from [android.net.NetworkCapabilities.getTransportInfo]. A future callback-based
 * implementation must register with FLAG_INCLUDE_LOCATION_INFO and cache the resulting WifiInfo.
 */
@Suppress("DEPRECATION") // One-shot SSID lookup; NetworkCallback requires an asynchronous cache.
fun getCurrentWifiInfo(context: Context): WifiInfo? {
    val appContext = context.applicationContext
    val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    return wifiManager?.connectionInfo
}
