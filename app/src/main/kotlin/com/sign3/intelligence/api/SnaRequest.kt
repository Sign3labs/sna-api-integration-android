package com.sign3.intelligence.api

internal sealed class SnaRequest {
    abstract val url: String
    abstract val headers: Map<String, String>

    data class Get(
        override val url: String,
        override val headers: Map<String, String>,
    ) : SnaRequest()

    data class Post(
        override val url: String,
        override val headers: Map<String, String>,
        val body: String,
    ) : SnaRequest()
}
