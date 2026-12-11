package com.sign3.intelligence.repo

import com.sign3.intelligence.api.DnsPolicy
import com.sign3.intelligence.api.DnsPolicyFilter
import com.sign3.intelligence.api.RedirectTrackingInterceptor
import com.sign3.intelligence.api.SnaApi
import com.sign3.intelligence.api.SnaRequest
import com.sign3.intelligence.api.SnaTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

internal class SnaRepositoryImpl(private val tracker: SnaTracker? = null) : SnaRepository {

    fun getSnaClient(timeout: Long, policy: DnsPolicy): SnaApi {
        val snaClient by lazy {
            OkHttpClient.Builder().apply {
                appendTimeout(timeout)
                dns(DnsPolicyFilter(policy))
                if (tracker != null) addNetworkInterceptor(RedirectTrackingInterceptor(tracker))
            }.build()
        }
        return Retrofit.Builder()
            .baseUrl(SEKURA_BASE_URL)
            .client(snaClient)
            .addConverterFactory(ScalarsConverterFactory.create())
            .build()
            .create(SnaApi::class.java)
    }

    private fun OkHttpClient.Builder.appendTimeout(timeout: Long) {
        connectTimeout(timeout, TimeUnit.MILLISECONDS)
        readTimeout(timeout, TimeUnit.MILLISECONDS)
        writeTimeout(timeout, TimeUnit.MILLISECONDS)
    }

    override suspend fun openOnCellular(
        request: SnaRequest,
        timeoutMs: Long,
        policy: DnsPolicy,
    ): Result<Response<String>> {
        val effectivePolicy = if (policy == DnsPolicy.ALL) {
            DnsPolicy.ALL
        } else {
            withContext(Dispatchers.IO) { selectPolicy(request.url, policy) }
                ?: return Result.failure(UnknownHostException("No DNS addresses found for ${request.url} with any policy"))
        }
        val client = getSnaClient(timeoutMs, effectivePolicy)
        val response = when (request) {
            is SnaRequest.Get -> client.makeSNARequest(request.url, request.headers)
            is SnaRequest.Post -> {
                val contentTypeValue = request.headers
                    .entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value
                val mediaType = contentTypeValue?.toMediaTypeOrNull() ?: JSON_MEDIA_TYPE
                val sanitizedHeaders = request.headers.filterKeys {
                    !it.equals("Content-Type", ignoreCase = true)
                }
                val requestBody = request.body.toRequestBody(mediaType)
                client.makePostRequest(request.url, sanitizedHeaders, requestBody)
            }
        }
        return Result.success(response)
    }

    fun selectPolicy(url: String, primaryPolicy: DnsPolicy): DnsPolicy? {
        val hostname = runCatching { URI(url).host }.getOrNull()
        if (hostname.isNullOrBlank()) return null
        val fallback = if (primaryPolicy == DnsPolicy.IPV6) DnsPolicy.IPV4 else DnsPolicy.IPV6
        return when {
            canResolve(hostname, primaryPolicy) -> {
                primaryPolicy
            }

            canResolve(hostname, fallback) -> {
                fallback
            }

            else -> null
        }
    }

    fun canResolve(hostname: String, policy: DnsPolicy): Boolean {
        return try {
            DnsPolicyFilter(policy).lookup(hostname).isNotEmpty()
        } catch (_: UnknownHostException) {
            false
        }
    }

    companion object {
        private const val SEKURA_BASE_URL = "http://80.in.safr.sekuramobile.com"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }

}
