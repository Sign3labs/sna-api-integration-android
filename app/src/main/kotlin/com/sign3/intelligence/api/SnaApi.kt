package com.sign3.intelligence.api

import android.util.Log
import androidx.core.net.toUri
import okhttp3.Dns
import okhttp3.RequestBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.HeaderMap
import retrofit2.http.POST
import retrofit2.http.Url
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

internal interface SnaApi {
    @GET
    suspend fun makeSNARequest(
        @Url url: String,
        @HeaderMap headers: Map<String, String>,
    ): Response<String>

    @POST
    suspend fun makePostRequest(
        @Url url: String,
        @HeaderMap headers: Map<String, String>,
        @Body body: RequestBody,
    ): Response<String>
}

internal class DnsPolicyFilter(private val policy: DnsPolicy) : Dns {

    @Throws(UnknownHostException::class)
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        val result = when (policy) {
            DnsPolicy.IPV6 -> addresses.filterIsInstance<Inet6Address>()
            DnsPolicy.IPV4 -> addresses.filterIsInstance<Inet4Address>()
            DnsPolicy.ALL -> addresses
        }
        Log.i("Sign3Util", "host: ${hostname.toUri()} ${addresses.joinToString { ", " }}")
        return result
    }
}

/**
 * Restricts DNS resolution to one address family on `fetchOverCellular` / `postOverCellular`.
 *
 * - [ALL] (default) — resolve both families.
 * - [IPV4] / [IPV6] — restrict to that family; if it has no records, the SDK falls back to
 *   the other family before failing.
 */
enum class DnsPolicy {
    IPV6, IPV4, ALL
}
