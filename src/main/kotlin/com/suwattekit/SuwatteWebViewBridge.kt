package com.suwattekit

import java.io.Closeable

/**
 * Response returned by `WebView.request(...)` inside a native WebView session.
 */
data class SuwatteWebViewResponse(
    val status: Int,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val data: String = ""
)

/**
 * Optional native WebView bridge for Suwatte sources that require browser JS evaluation
 * (e.g. `globalThis.WebView.load`, `evaluate`, `request`, `invalidate`).
 */
interface SuwatteWebViewBridge : Closeable {
    suspend fun load(
        sessionId: String,
        url: String,
        persistent: Boolean = true,
        blockImages: Boolean = true,
        timeoutMs: Long = 30_000L,
        headers: Map<String, String> = emptyMap()
    )

    suspend fun evaluate(
        sessionId: String,
        script: String,
        argsJson: String? = null,
        timeoutMs: Long = 30_000L
    ): String?

    suspend fun request(
        sessionId: String,
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        timeoutMs: Long = 30_000L
    ): SuwatteWebViewResponse

    suspend fun invalidate(sessionId: String)

    override fun close() {}
}
