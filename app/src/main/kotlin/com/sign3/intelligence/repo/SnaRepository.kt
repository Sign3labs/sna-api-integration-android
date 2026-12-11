package com.sign3.intelligence.repo

import com.sign3.intelligence.api.DnsPolicy
import com.sign3.intelligence.api.SnaRequest
import retrofit2.Response

internal interface SnaRepository {
    suspend fun openOnCellular(
        request: SnaRequest,
        timeoutMs: Long,
        policy: DnsPolicy,
    ): Result<Response<String>>
}
