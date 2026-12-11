package com.sign3.intelligence.cellular

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TelephonyNetworkSpecifier
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import com.sign3.intelligence.api.DnsPolicy
import com.sign3.intelligence.api.SnaRequest
import com.sign3.intelligence.repo.SnaRepository
import com.sign3.intelligence.sim.isDataToggleOn
import kotlinx.coroutines.CompletableDeferred
import retrofit2.Response
import java.util.Timer
import java.util.TimerTask
import kotlin.concurrent.schedule

/**
 * Requests the cellular network from the system and binds the process to it. Some devices
 * (e.g. Samsung, Huawei) hide cellular while Wi-Fi is active even when it is available; this
 * forces cellular to be visible to the process so the SNA request goes out over it.
 */
internal class Sign3CellularNetwork(private val context: Context, private val snaRepository: SnaRepository) {

    private val connectivityManager by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    private var cellularNetworkCallBack: ConnectivityManager.NetworkCallback? = null

    private var timeoutTask: TimerTask? = null

    // Only the data-SIM toggle, NOT the visible-transport scan: an OEM that hides cellular under
    // Wi-Fi must not abort here before requestNetwork gets a chance to bring cellular up.
    fun isCellularDataEnabled(): Boolean {
        return isDataToggleOn(context)
    }

    suspend fun openOnCellular(
        request: SnaRequest,
        timeout: Long = 15_000,
        policy: DnsPolicy = DnsPolicy.ALL,
    ): Result<Response<String>> {
        checkNetworks()
        val deferred = CompletableDeferred<Pair<Boolean, () -> Unit>>()
        execute { isSuccess, afterApiCall ->
            deferred.complete(Pair(isSuccess, afterApiCall))
        }
        val result = deferred.await()
        val isSuccess = result.first
        val afterApiCall = result.second
        return if (isSuccess) {
            Log.d(TAG, "-> After forcing isAvailable? ${isCellularAvailable()}")
            Log.d(TAG, "-> After forcing isBound? ${isCellularBoundToProcess()}")
            try {
                snaRepository.openOnCellular(request, timeout, policy)
            } finally {
                // Always restore routing and unregister the callback, even if the
                // HTTP call throws. Otherwise the process stays bound to cellular
                // and the leftover callback makes the next request hang forever.
                afterApiCall()
            }
        } else {
            Result.failure(Exception("Failed to switch on mobile data!!!"))
        }
    }

    private fun execute(onCompletion: (isSuccess: Boolean, afterNetworkCall: () -> Unit) -> Unit) {
        val capabilities = intArrayOf(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val transportTypes = intArrayOf(NetworkCapabilities.TRANSPORT_CELLULAR)
        forceCellular(capabilities, transportTypes, onCompletion)
    }

    // Release the cellular network request when done.
    private fun afterCellularApiCompleted() {
        unregisterCellularNetworkListener()
        bind(null)
    }

    private fun forceCellular(
        capabilities: IntArray,
        transportTypes: IntArray,
        onCompletion: ForceEnableCallback
    ) {
        Log.d(TAG, "------ Forcing Cellular ------")
        try {
            if (!isCellularDataEnabled()) {
                Log.d(TAG, "Mobile Data is NOT enabled, we can not force cellular!")
                onCompletion(false, this@Sign3CellularNetwork::afterCellularApiCompleted)
                return
            } else {
                Log.d(TAG, "-> Mobile Data is Enabled!")
            }
        } catch (ex: Exception) {
            Log.d(TAG, "-> error: ${ex.message}")
        }


        if (cellularNetworkCallBack == null) {
            cellularNetworkCallBack = object : ConnectivityManager.NetworkCallback() {

                override fun onAvailable(network: Network) {
                    Log.i(TAG, "Cellular OnAvailable:")
                    networkInfo(network)
                    try {
                        // Bind the process to this network so all new sockets use cellular.
                        Log.i(TAG, "Binding to process:")
                        bind(network)
                        Log.i(TAG, "  Binding finished. Is Main thread? ${isMainThread()}")
                        cancelTimeout()
                        // The HTTP call must run inside this success callback (network is bound now).
                        onCompletion(
                            true,
                            this@Sign3CellularNetwork::afterCellularApiCompleted
                        )
                    } catch (e: IllegalStateException) {
                        Log.d(TAG, "ConnectivityManager.NetworkCallback.onAvailable: $e")
                        cancelTimeout()
                        onCompletion(false, this@Sign3CellularNetwork::afterCellularApiCompleted)
                    }
                }

                override fun onLost(network: Network) {
                    Log.d(TAG, "Cellular OnLost:")
                    networkInfo(network)
                    super.onLost(network)
                }

                override fun onUnavailable() {
                    Log.d(TAG, "Cellular onUnavailable")
                    // On timeout the system already unregistered the callback; just null it.
                    cellularNetworkCallBack = null
                    onCompletion(false, this@Sign3CellularNetwork::afterCellularApiCompleted)
                    super.onUnavailable()
                }
            }
            Log.d(TAG, "Creating a network builder on Main thread? ${isMainThread()}")
            val request = NetworkRequest.Builder()
            request.removeTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            request.removeTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH)

            for (capability in capabilities) {
                request.addCapability(capability)
            }
            for (transportType in transportTypes) {
                request.addTransportType(transportType)
            }
            Log.d(TAG, "Cellular requested")
            requestNetwork(request.build(), onCompletion)
            Log.d(TAG, "Forcing Cellular - Requesting to registered...")
        } else {
            Log.d(TAG, "There is already a Listener registered.")
            // Fail fast instead of leaving the caller hanging on deferred.await():
            // a stale registration must not block a new request indefinitely.
            onCompletion(false, this@Sign3CellularNetwork::afterCellularApiCompleted)
        }
    }

    private fun bind(network: Network?) {
        connectivityManager.bindProcessToNetwork(network)
    }

    private fun requestNetwork(request: NetworkRequest, onCompletion: ForceEnableCallback) {
        // The request lives until unregisterNetworkCallback or app exit. Pre-O has no built-in
        // request timeout, so schedule one manually.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            timeoutTask = Timer("Setting Up", true).schedule(TIME_OUT) {
                Log.d(TAG, "Timeout...")
                Thread { onCompletion(false, this@Sign3CellularNetwork::afterCellularApiCompleted) }.start()
            }
            connectivityManager.requestNetwork(
                request,
                cellularNetworkCallBack as ConnectivityManager.NetworkCallback
            )
        } else {
            connectivityManager.requestNetwork(
                request,
                cellularNetworkCallBack as ConnectivityManager.NetworkCallback,
                TIME_OUT.toInt()
            )
        }
    }

    private fun cancelTimeout() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Log.d(TAG, "Cancelling timeout")
            timeoutTask?.cancel()
        }
    }

    private fun unregisterCellularNetworkListener() {
        Log.d(TAG, "UnregisteringCellularNetworkListener")
        cellularNetworkCallBack?.let {
            Log.d(TAG, "CallBack available, unregistering it.")
            connectivityManager.unregisterNetworkCallback(cellularNetworkCallBack as ConnectivityManager.NetworkCallback)
            cellularNetworkCallBack = null
        }
    }

    private fun isMainThread(): Boolean {
        return Looper.myLooper() == Looper.getMainLooper()
    }

    private fun checkNetworks() {
        Log.d(TAG, "----- Check Network ------")
        Log.d(TAG, "Is Default Network Active? " + connectivityManager.isDefaultNetworkActive.toString())
        boundNetwork()
        activeNetworkInfo()
        availableNetworks()
    }

    private fun isCellular(network: Network): Boolean {
        val caps = connectivityManager.getNetworkCapabilities(network)
        caps?.let {
            if (it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            ) {
                return true
            }
        }
        return false
    }

    private fun isCellularAvailable(): Boolean {
        val networks = connectivityManager.allNetworks
        var available = false
        for (network in networks) {
            available = isCellular(network)
            if (available) break
        }
        return available
    }

    private fun isCellularBoundToProcess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) { // API 23
            connectivityManager.boundNetworkForProcess?.let {
                return isCellular(it)
            }
        }
        return false
    }

    companion object {
        private const val TAG = "Sign3Util"
        private const val TIME_OUT: Long = 5000
    }

    private fun boundNetwork() { // API 23
        Log.d(TAG, "----- Bound network ----")
        connectivityManager.boundNetworkForProcess?.let { networkInfo(it) }
    }

    private fun activeNetworkInfo() { // API 23
        Log.d(TAG, "----- Active network ----")
        connectivityManager.activeNetwork?.let { networkInfo(it) }
    }

    @RequiresApi(api = Build.VERSION_CODES.R) // 30
    private fun networkType(capability: NetworkCapabilities) {
        when (capability.networkSpecifier) {
            is TelephonyNetworkSpecifier -> Log.d(TAG, "Cellular network")
            is WifiNetworkSpecifier -> Log.d(TAG, "Wifi network")
            is WifiAwareNetworkSpecifier -> Log.d(TAG, "Wifi Aware network")
        }
    }

    private fun availableNetworks() {
        Log.d(TAG, "----------Available Networks----------")
        val networks = connectivityManager.allNetworks
        for (network in networks) {
            networkInfo(network)
            val caps = connectivityManager.getNetworkCapabilities(network)
            caps?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { // IF >= API Level 30
                    networkType(it)
                    Log.d(TAG, "Signal Strength : " + it.signalStrength)

                    if (it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        Log.d(TAG, "Cap: Internet Capability")
                    }
                    if (it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        Log.d(TAG, "Cap: Cellular")
                    }
                    if (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE)) {
                        Log.d(TAG, "Cap: Wifi Aware")
                    }
                    if (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        Log.d(TAG, "Cap: Wifi")
                    }
                    if (it.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) {
                        Log.d(TAG, "Cap: Bluetooth")
                    }
                }
            }
        }
    }

    private fun networkInfo(network: Network) {
        fun linkName(network: Network): String {
            val networkLinkProperties = connectivityManager.getLinkProperties(network)
            return networkLinkProperties?.interfaceName ?: "None"
        }
        Log.d(TAG, "Name:" + linkName(network))
        linkAddresses(network)
    }

    private fun linkAddresses(network: Network) {
        val activeNetworkLinkProperties = connectivityManager.getLinkProperties(network)
        activeNetworkLinkProperties?.linkAddresses?.let {
            for (address in it) {
                Log.d(TAG, "Address: $address")
            }
        }
    }
}

private typealias ForceEnableCallback = (isSuccess: Boolean, afterApiCallback: (() -> Unit)) -> Unit
