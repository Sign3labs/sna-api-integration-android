package com.sign3.intelligence.api

import kotlinx.coroutines.CancellationException
import okhttp3.Interceptor
import okhttp3.Response
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

/**
 * Sink for SNA telemetry events. The same event names / attribute keys / category strings are
 * shared with the iOS app, so keep them in sync when editing.
 */
fun interface SnaTracker {
    fun onEvent(name: String, attrs: Map<String, Any?>)
}

/** Maps a thrown exception onto a stable, cross-platform category string. */
fun classifySnaError(e: Throwable): String {
    val msg = e.message
    return when {
        e is UnknownHostException -> "DNS_RESOLUTION"
        e is UnknownServiceException -> "CLEARTEXT_BLOCKED"
        e is SSLException -> "TLS_ERROR"
        e is SocketTimeoutException -> "TIMEOUT"
        e is ConnectException -> "CONNECT_FAILED"
        e is ProtocolException && msg?.contains("follow-up") == true -> "TOO_MANY_REDIRECTS"
        e is SocketException -> "CONNECTION_LOST"
        e is CancellationException -> "CANCELLED"
        msg == "Failed to switch on mobile data!!!" -> "NO_CELLULAR"
        msg?.startsWith("Missing required argument") == true -> "INVALID_URL"
        else -> "UNKNOWN"
    }
}

/**
 * OkHttp network interceptor — runs once per network hop, so it sees each redirect individually.
 * Emits a start/completed pair per hop and a redirect event whenever the server responds 3xx.
 * Paths are logged without the query string.
 */
internal class RedirectTrackingInterceptor(private val tracker: SnaTracker) : Interceptor {

    private val hopCounter = AtomicInteger(0)

    override fun intercept(chain: Interceptor.Chain): Response {
        val hop = hopCounter.incrementAndGet()
        val request = chain.request()
        val url = request.url
        tracker.onEvent(
            "sna_hop_started",
            mapOf(
                "hop" to hop,
                "method" to request.method,
                "scheme" to url.scheme,
                "host" to url.host,
                "path" to url.encodedPath, // never the query string
            ),
        )

        val start = System.currentTimeMillis()
        val response = chain.proceed(request)
        val durationMs = System.currentTimeMillis() - start

        tracker.onEvent(
            "sna_hop_completed",
            mapOf(
                "hop" to hop,
                "status" to response.code,
                "durationMs" to durationMs,
            ),
        )

        if (response.code in 300..399) {
            val toUrl = response.header("Location")?.let { url.resolve(it) }
            tracker.onEvent(
                "sna_redirect",
                mapOf(
                    "hop" to hop,
                    "status" to response.code,
                    "fromHost" to url.host,
                    "toHost" to toUrl?.host,
                    "schemeChange" to (toUrl != null && toUrl.scheme != url.scheme),
                ),
            )
        }

        return response
    }
}
