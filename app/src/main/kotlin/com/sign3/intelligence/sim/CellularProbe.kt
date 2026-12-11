package com.sign3.intelligence.sim

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tiered mobile-data check for SNA. Answers "can we actually reach the internet over cellular?"
 * without being fooled by OEMs (Samsung/Huawei) that hide the cellular transport while Wi-Fi is on.
 */

/**
 * Data-SIM mobile-data toggle only — OEM/Wi-Fi independent. Reads the default data subscription's
 * [TelephonyManager] so a dual-SIM device reports the SIM that will actually carry data.
 */
fun isDataToggleOn(context: Context): Boolean {
    return try {
        val tm = dataTelephonyManager(context)
        if (tm.simState != TelephonyManager.SIM_STATE_READY) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            tm.isDataEnabled
        } else {
            @Suppress("DEPRECATION")
            tm.dataState == TelephonyManager.DATA_CONNECTED
        }
    } catch (_: Exception) {
        false
    }
}

/** `true` when a cellular transport is already visible to the process. */
fun hasCellularTransport(context: Context): Boolean {
    return try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        cm.allNetworks.any {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        }
    } catch (_: Exception) {
        false
    }
}

/**
 * Three-tier check:
 *  1. Toggle off → not usable.
 *  2. Cellular transport already visible → usable.
 *  3. Toggle on but cellular hidden (e.g. Samsung/Huawei route it under Wi-Fi) → actively request
 *     a cellular network and see whether the system can bring one up.
 */
suspend fun isCellularDataUsable(context: Context, probeTimeoutMs: Int = 3000): Boolean {
    // Tier 1.
    if (!isDataToggleOn(context)) return false
    // Tier 2.
    if (hasCellularTransport(context)) return true

    // Tier 3.
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()
    val result = CompletableDeferred<Boolean>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            result.complete(true)
        }

        override fun onUnavailable() {
            result.complete(false)
        }
    }
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            cm.requestNetwork(request, callback, probeTimeoutMs)
        } else {
            cm.requestNetwork(request, callback)
        }
        withTimeoutOrNull((probeTimeoutMs + 500).toLong()) { result.await() } ?: false
    } catch (_: Exception) {
        false
    } finally {
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
            // Already unregistered / never registered.
        }
    }
}

/** [TelephonyManager] for the default data subscription, falling back to the default one. */
private fun dataTelephonyManager(context: Context): TelephonyManager {
    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    return runCatching {
        tm.createForSubscriptionId(SubscriptionManager.getDefaultDataSubscriptionId())
    }.getOrNull() ?: tm
}
