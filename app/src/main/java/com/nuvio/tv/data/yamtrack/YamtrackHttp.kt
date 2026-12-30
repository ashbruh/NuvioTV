package com.nuvio.tv.data.yamtrack

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.IOException

internal const val API_RESPONSE_MAX_BYTES = 16 * 1024 * 1024

/**
 * The HTTP client the Yamtrack code shares with Nuvio's mobile and desktop apps: redirects are
 * handled by hand (password sign-in reads them), and errors are answers, not exceptions.
 */
internal fun createApiHttpClient(): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout) {
        requestTimeoutMillis = 30_000
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 30_000
    }
    engine {
        config {
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(false)
        }
    }
}

private val plainClient: HttpClient by lazy {
    HttpClient(OkHttp) {
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 30_000
        }
    }
}

/** GET of a small public JSON document (the anime ID mappings service). */
internal suspend fun httpGetText(url: String): String {
    val response = plainClient.get(url) { header("User-Agent", YamtrackConfig.USER_AGENT) }
    val body = readBoundedResponseBody(response.bodyAsChannel(), response.contentLength())
    if (!response.status.isSuccess()) throw IOException("HTTP ${response.status.value}")
    return body
}

internal suspend fun readBoundedResponseBody(
    channel: ByteReadChannel,
    contentLength: Long?,
    maxBytes: Int = API_RESPONSE_MAX_BYTES,
): String {
    if (contentLength != null && contentLength > maxBytes) throw IOException("Response exceeds size limit")
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8_192)
    while (true) {
        val count = channel.readAvailable(buffer, 0, buffer.size)
        if (count == -1) break
        if (count == 0) continue
        if (out.size() + count > maxBytes) throw IOException("Response exceeds size limit")
        out.write(buffer, 0, count)
    }
    return out.toString(Charsets.UTF_8.name())
}
