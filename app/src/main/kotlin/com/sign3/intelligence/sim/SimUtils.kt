package com.sign3.intelligence.sim

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.annotation.RequiresPermission

internal object SimUtils {

    /**
     * @return [android.telephony.TelephonyManager] for data sim in fallback default [android.telephony.TelephonyManager] is captured
     */
    private fun getDataOrDefaultTelephonyManager(context: Context): TelephonyManager {
        val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        return runCatching {
            val dataSubscriptionId = SubscriptionManager.getDefaultDataSubscriptionId()
            telephonyManager.createForSubscriptionId(dataSubscriptionId)
        }.getOrNull() ?: run {
            telephonyManager
        }
    }

    /**
     * Reads MCC + MNC for the data SIM.
     *
     * Priority:
     *   1. `networkOperator` (current registered carrier)
     *   2. `simOperator` (fallback)
     *
     * @return Map<String, String> when the SIM is ready, else null.
     */
    fun getMccMnc(context: Context): Map<String, String> {
        val telephonyManager = getDataOrDefaultTelephonyManager(context)
        if (telephonyManager.simState != TelephonyManager.SIM_STATE_READY) return emptyMap()
        val carrierName = telephonyManager.networkOperatorName ?: ""
        // try fetching mcc and mnc from network operator if any error occurs then fallback to sim operator
        val simOperatorCode = try {
            (telephonyManager.networkOperator ?: "").ifEmpty { telephonyManager.simOperator }
        } catch (_: Exception) {
            telephonyManager.simOperator
        } ?: return emptyMap()
        if (simOperatorCode.length < 4) return emptyMap()
        val mnc = simOperatorCode.substring(3)            // Extracting MNC from operator code
        val mcc = simOperatorCode.substring(0, 3)         // Extracting MCC from operator code
        return mapOf(
            "mcc" to mcc, "mnc" to mnc, "carrierName" to carrierName
        )
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    internal fun isMobileDataEnabled(context: Context): Boolean {
        val tm = getDataOrDefaultTelephonyManager(context)
        if (!isDataEnabled(tm, context)) return false
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.any { network ->
                cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            }
        } catch (_: Exception) {
            false
        }
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    private fun isDataEnabled(tm: TelephonyManager, fallback: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                tm.isDataEnabled
            } else {
                tm.dataState == TelephonyManager.DATA_CONNECTED
            }
        } catch (ex: Exception) {
            isCellularConnected(fallback)
        }
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    private fun isCellularConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return try {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        } catch (_: Exception) {
            false
        }
    }
}
