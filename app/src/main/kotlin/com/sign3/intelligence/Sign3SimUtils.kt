package com.sign3.intelligence

import android.content.Context
import com.sign3.intelligence.api.DnsPolicy
import com.sign3.intelligence.api.SnaRequest
import com.sign3.intelligence.api.SnaTracker
import com.sign3.intelligence.api.classifySnaError
import com.sign3.intelligence.cellular.Sign3CellularNetwork
import com.sign3.intelligence.repo.SnaRepositoryImpl
import com.sign3.intelligence.sim.SimUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import retrofit2.Response
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Result of a cellular-pinned HTTP exchange. */
sealed interface SimResponse {
    /** An HTTP exchange completed (including 4xx / 5xx). */
    data class Api(val statusCode: Int, val contentType: String?, val body: String?) : SimResponse

    /** No HTTP response — timeout, no cellular, cancelled, bad URL, pre-flight reject. */
    data class Error(val errorMessage: String) : SimResponse
}

/**
 * Entry point for cellular-pinned HTTP and data-SIM utilities used for Silent Network
 * Authentication (SNA): [isMobileDataOn], [getDataSimDetail], [fetchOverCellular],
 * [postOverCellular], [clean].
 *
 * Pass an application-scoped [Context] (used for ConnectivityManager / TelephonyManager).
 * An optional [tracker] receives SNA telemetry (per-hop timings, redirects, failure categories).
 */
class Sign3SimUtils(context: Context, private val tracker: SnaTracker? = null) {

    private val ctx: Context = context.applicationContext

    // The whole cellular-pinned chain (OkHttpClient build, HTTP call, body read) stays off Main.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var cellularNetwork: Sign3CellularNetwork? = null

    // Single in-flight slot: one exchange at a time. A new fetch/post or clean() cancels the previous.
    private var inFlight: Deferred<SimResponse>? = null

    /** Returns `true` when cellular data is reachable. Gate the SNA flow on this — SNA needs cellular, not Wi-Fi. */
    suspend fun isMobileDataOn(): Boolean = SimUtils.isMobileDataEnabled(ctx)

    /** Returns the data SIM's `mcc` / `mnc` / `carrierName`, or an empty map when no SIM is ready. */
    fun getDataSimDetail(): Map<String, String> = SimUtils.getMccMnc(ctx)

    /** HTTP GET on [url], pinned to the cellular interface. */
    suspend fun fetchOverCellular(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeout: Duration = 15.seconds,
        dnsPolicy: DnsPolicy = DnsPolicy.ALL,
    ): SimResponse {
        if (url.isBlank()) return SimResponse.Error("Missing required argument 'url'")
        return launchOnCellular(
            SnaRequest.Get(url, headers),
            timeout.inWholeMilliseconds,
            dnsPolicy,
        )
    }

    /** HTTP POST on [url], pinned to the cellular interface. A blank [body] is rejected pre-flight. */
    suspend fun postOverCellular(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String,
        timeout: Duration = 15.seconds,
        dnsPolicy: DnsPolicy = DnsPolicy.ALL,
    ): SimResponse {
        if (url.isBlank()) return SimResponse.Error("Missing required argument 'url'")
        // Reject blank body before binding to cellular.
        if (body.isBlank()) return SimResponse.Error("Missing required argument 'body'")
        return launchOnCellular(
            SnaRequest.Post(url, headers, body),
            timeout.inWholeMilliseconds,
            dnsPolicy,
        )
    }

    /**
     * Cancels any in-flight [fetchOverCellular] / [postOverCellular]; no-op otherwise.
     * The cancelled call resolves with a [SimResponse.Error].
     */
    fun clean() {
        inFlight?.cancel()
        inFlight = null
    }

    private suspend fun launchOnCellular(
        request: SnaRequest,
        timeoutMs: Long,
        policy: DnsPolicy,
    ): SimResponse {
        // A new call supersedes any previous in-flight one.
        inFlight?.cancel()
        val network = cellularNetwork
            ?: Sign3CellularNetwork(ctx, SnaRepositoryImpl(tracker)).also { cellularNetwork = it }
        val deferred = scope.async {
            val outcome = try {
                network.openOnCellular(request, timeoutMs, policy)
            } catch (e: Exception) {
                Result.failure(e)
            }
            toSimResponse(outcome)
        }
        inFlight = deferred
        return try {
            deferred.await()
        } catch (_: CancellationException) {
            // A superseded or clean()'d call resolves as an error rather than throwing.
            SimResponse.Error("Request cancelled")
        }
    }

    /**
     * success → [SimResponse.Api] (Content-Type header or null; success body, else error body).
     * failure → [SimResponse.Error] with the exception message.
     */
    private fun toSimResponse(result: Result<Response<String>>): SimResponse {
        return when {
            result.isSuccess -> {
                val response = result.getOrThrow()
                val contentType = response.headers()["Content-Type"]
                val body = if (response.isSuccessful) {
                    response.body()
                } else {
                    response.errorBody()?.string()
                }
                SimResponse.Api(
                    statusCode = response.code(),
                    contentType = contentType,
                    body = body,
                )
            }

            else -> {
                val throwable = result.exceptionOrNull()
                val errorMessage = throwable?.message ?: "No error in exception!!"
                if (throwable != null) {
                    tracker?.onEvent(
                        "sna_exchange_failed",
                        mapOf(
                            "category" to classifySnaError(throwable),
                            "message" to errorMessage,
                        ),
                    )
                }
                SimResponse.Error(errorMessage)
            }
        }
    }
}
