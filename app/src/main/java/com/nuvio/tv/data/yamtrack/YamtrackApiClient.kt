package com.nuvio.tv.data.yamtrack

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.contentLength
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal data class YamtrackResponse(
    val status: Int,
    val body: String,
    val contentType: String?,
    val location: String? = null,
    val cookies: List<String> = emptyList(),
) {
    fun json(): JsonObject? = runCatching { yamtrackJson.parseToJsonElement(body) as? JsonObject }.getOrNull()

    val isHtml: Boolean
        get() = contentType?.contains("html", ignoreCase = true) == true ||
            body.trimStart().startsWith("<", ignoreCase = true)

    val isSuccess: Boolean get() = status in 200..299

    /** The official API reports errors as {"detail": ...} or {"errors": {...}}. */
    fun errorMessage(): String? {
        val root = json() ?: return null
        (root["detail"] as? JsonPrimitive)?.contentOrNull?.let { return it }
        val errors = root["errors"] as? JsonObject ?: return null
        return errors.values.firstNotNullOfOrNull { value ->
            when (value) {
                is JsonPrimitive -> value.contentOrNull
                is JsonArray -> value.firstOrNull()?.jsonPrimitive?.contentOrNull
                else -> null
            }
        }
    }

    fun string(key: String): String? = (json()?.get(key) as? JsonPrimitive)?.contentOrNull
}

internal enum class YamtrackServerCheck { OK, NOT_YAMTRACK, API_DISABLED, BLOCKED_BY_PROXY, UNREACHABLE }

/** Talks to Yamtrack's official REST API (`/api/v1/`, Yamtrack 0.27+ with API_ENABLED=True). */
internal class YamtrackApiClient(
    private val store: YamtrackAuthStore,
    private val client: HttpClient = createApiHttpClient(),
) {
    /** Checks that the address is a Yamtrack server with its API turned on. */
    suspend fun checkServer(serverUrl: String): YamtrackServerCheck {
        val info = try {
            send(serverUrl, HttpMethod.Get, YamtrackConfig.OFFICIAL_PATH + "info/", null, null)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return YamtrackServerCheck.UNREACHABLE
        }
        return when {
            info.isSuccess && info.json()?.containsKey("version") == true -> YamtrackServerCheck.OK
            info.isHtml || info.status == 401 || info.status == 403 -> YamtrackServerCheck.BLOCKED_BY_PROXY
            info.status == 404 && info.errorMessage()?.contains("disabled", ignoreCase = true) == true ->
                YamtrackServerCheck.API_DISABLED
            else -> YamtrackServerCheck.NOT_YAMTRACK
        }
    }

    /**
     * Signs in on Yamtrack's own sign-in page and reads the account's API token from
     * Settings > Integrations: the official API has no password sign-in of its own. Nothing but
     * the token is kept.
     */
    suspend fun exchangePassword(serverUrl: String, username: String, password: String): Pair<String, String?> {
        val base = serverUrl.trimEnd('/')
        val loginUrl = "$base/accounts/login/"
        val cookies = mutableMapOf<String, String>()

        val form = web(loginUrl, HttpMethod.Get, null, cookies, referer = null)
        cookies += form.cookieValues()
        val csrf = htmlAttribute(form.body, "name=\"csrfmiddlewaretoken\"", "value")
            ?: throw YamtrackAuthException(
                if (form.isSuccess && !form.isHtml) YamtrackAuthError.NOT_YAMTRACK else YamtrackAuthError.BLOCKED_BY_PROXY,
            )

        val body = listOf("csrfmiddlewaretoken" to csrf, "login" to username, "password" to password)
            .joinToString("&") { (key, value) -> "$key=${value.encodeURLParameter()}" }
        val posted = web(loginUrl, HttpMethod.Post, body, cookies, referer = loginUrl)
        cookies += posted.cookieValues()
        when {
            posted.status == 429 -> throw YamtrackAuthException(YamtrackAuthError.RATE_LIMITED)
            posted.status in 300..399 && posted.location?.contains("/accounts/login") != true -> Unit
            posted.isSuccess -> throw YamtrackAuthException(YamtrackAuthError.INVALID_CREDENTIALS)
            else -> throw YamtrackApiException(posted.status, "Yamtrack refused the sign-in")
        }

        // Yamtrack accepted the password. If the integrations page then redirects anywhere but
        // Yamtrack's own sign-in, or answers with a page that has no token, an auth proxy such as
        // Pangolin is guarding it: say so rather than calling the password wrong.
        val page = web("$base/settings/integrations", HttpMethod.Get, null, cookies, referer = null)
        if (page.status in 300..399) {
            throw YamtrackAuthException(
                if (isYamtrackSignIn(page.location, base)) YamtrackAuthError.INVALID_CREDENTIALS
                else YamtrackAuthError.INTEGRATIONS_BLOCKED,
            )
        }
        val token = htmlAttribute(page.body, "id=\"token\"", "value")?.takeIf(String::isNotBlank)
            ?: throw YamtrackAuthException(YamtrackAuthError.INTEGRATIONS_BLOCKED)
        return token to username
    }

    private fun isYamtrackSignIn(location: String?, base: String): Boolean = when {
        location == null -> false
        location.startsWith("/") -> location.startsWith("/accounts/login")
        else -> location.startsWith("$base/accounts/login")
    }

    /** True when the token is accepted by the official API. */
    suspend fun verifyToken(serverUrl: String, token: String): Boolean {
        val response = send(serverUrl, HttpMethod.Get, YamtrackConfig.OFFICIAL_PATH + "media/?limit=1", null, token)
        return when {
            response.isSuccess -> true
            response.status == 401 || response.status == 403 -> false
            else -> throw YamtrackApiException(response.status, response.errorMessage())
        }
    }

    /**
     * An official API call with the profile's token. A 401 means the token was revoked
     * (regenerated in Yamtrack's settings), so the profile is signed out. 400, 404 and 409 are
     * returned to the caller: they mean Yamtrack could not match or accept the item, which is not
     * worth retrying.
     */
    suspend fun call(
        scope: YamtrackAuthScope,
        method: HttpMethod,
        path: String,
        body: JsonElement? = null,
    ): YamtrackResponse {
        var attempt = 0
        while (true) {
            attempt += 1
            store.checkScope(scope)
            val (serverUrl, token) = store.credentials()
                ?: throw YamtrackAuthException(YamtrackAuthError.AUTHORIZATION_REVOKED)
            val response = try {
                send(serverUrl, method, YamtrackConfig.OFFICIAL_PATH + path, body, token)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Only reads are retried after a dropped connection: a write may have landed.
                if (attempt >= MAX_ATTEMPTS || method != HttpMethod.Get) throw error
                delay(RETRY_DELAY_MS * attempt)
                continue
            }
            store.checkScope(scope)
            when {
                response.status == 401 -> {
                    store.clearAuth(scope, YamtrackAuthError.AUTHORIZATION_REVOKED, token)
                    throw YamtrackAuthException(YamtrackAuthError.AUTHORIZATION_REVOKED)
                }
                response.isHtml -> throw YamtrackAuthException(YamtrackAuthError.BLOCKED_BY_PROXY)
                response.status == 404 && response.errorMessage()?.contains("API is disabled", ignoreCase = true) == true ->
                    throw YamtrackAuthException(YamtrackAuthError.API_DISABLED)
                response.isSuccess || response.status == 404 || response.status == 400 || response.status == 409 ->
                    return response
                (response.status >= 500 || response.status == 429) && attempt < MAX_ATTEMPTS ->
                    delay(RETRY_DELAY_MS * attempt)
                else -> throw YamtrackApiException(response.status, response.errorMessage())
            }
        }
    }

    /** GET of an official path; null when Yamtrack answers 404 (not found). */
    suspend fun getJson(scope: YamtrackAuthScope, path: String): JsonObject? {
        val response = call(scope, HttpMethod.Get, path)
        if (response.status == 404) return null
        if (!response.isSuccess) throw YamtrackApiException(response.status, response.errorMessage())
        return response.json() ?: throw YamtrackApiException(response.status, "Unexpected response from Yamtrack")
    }

    private suspend fun send(
        serverUrl: String,
        requestMethod: HttpMethod,
        path: String,
        body: JsonElement?,
        token: String?,
    ): YamtrackResponse {
        val url = serverUrl.trimEnd('/') + "/" + path
        return client.prepareRequest(url) {
            method = requestMethod
            header("Accept", "application/json")
            header("User-Agent", YamtrackConfig.USER_AGENT)
            token?.let { header("Authorization", "Bearer $it") }
            body?.let { setBody(TextContent(it.toString(), ContentType.Application.Json)) }
        }.execute { response ->
            YamtrackResponse(
                status = response.status.value,
                body = readBoundedResponseBody(response.bodyAsChannel(), response.contentLength()),
                contentType = response.headers["Content-Type"],
            )
        }
    }

    /** A web-page request for the sign-in flow: cookies by hand, redirects not followed. */
    private suspend fun web(
        url: String,
        requestMethod: HttpMethod,
        formBody: String?,
        cookies: Map<String, String>,
        referer: String?,
    ): YamtrackResponse = client.prepareRequest(url) {
        method = requestMethod
        header("Accept", "text/html")
        header("User-Agent", YamtrackConfig.USER_AGENT)
        if (cookies.isNotEmpty()) header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        referer?.let {
            header("Referer", it)
            header("Origin", it.substringBefore("://") + "://" + it.substringAfter("://").substringBefore('/'))
        }
        formBody?.let { setBody(TextContent(it, ContentType.Application.FormUrlEncoded)) }
    }.execute { response ->
        YamtrackResponse(
            status = response.status.value,
            body = readBoundedResponseBody(response.bodyAsChannel(), response.contentLength()),
            contentType = response.headers["Content-Type"],
            location = response.headers["Location"],
            cookies = response.headers.getAll("Set-Cookie").orEmpty(),
        )
    }

    /** Fetches a large public file (the anime mappings), following redirects. */
    suspend fun download(url: String, maxBytes: Int): String {
        var current = url
        repeat(MAX_REDIRECTS) {
            var next: String? = null
            val text: String? = client.prepareRequest(current) {
                method = HttpMethod.Get
                header("User-Agent", YamtrackConfig.USER_AGENT)
            }.execute { response ->
                val location = response.headers["Location"]
                when {
                    response.status.value in 300..399 && location != null -> {
                        next = location
                        null
                    }
                    response.status.value in 200..299 ->
                        readBoundedResponseBody(response.bodyAsChannel(), response.contentLength(), maxBytes)
                    else -> throw YamtrackApiException(response.status.value, "Download failed")
                }
            }
            if (text != null) return text
            current = next ?: throw YamtrackApiException(0, "Download failed")
        }
        throw YamtrackApiException(0, "Too many redirects")
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val MAX_REDIRECTS = 5
        const val RETRY_DELAY_MS = 2_000L
    }
}

/** csrftoken / sessionid values from Set-Cookie headers (also when an engine joins them with commas). */
internal fun YamtrackResponse.cookieValues(): Map<String, String> {
    val found = mutableMapOf<String, String>()
    val pattern = Regex("""(?:^|[,;]\s*)(csrftoken|sessionid)=([^;,\s]*)""")
    cookies.forEach { header ->
        pattern.findAll(header).forEach { match -> found[match.groupValues[1]] = match.groupValues[2] }
    }
    return found.filterValues(String::isNotEmpty)
}

/** The value of [attribute] in the HTML tag that contains [marker], HTML entities decoded. */
internal fun htmlAttribute(html: String, marker: String, attribute: String): String? {
    val at = html.indexOf(marker).takeIf { it >= 0 } ?: return null
    val start = html.lastIndexOf('<', at).takeIf { it >= 0 } ?: at
    val end = html.indexOf('>', at).takeIf { it >= 0 } ?: return null
    val tag = html.substring(start, end)
    val key = "$attribute=\""
    val from = tag.indexOf(key).takeIf { it >= 0 }?.plus(key.length) ?: return null
    val to = tag.indexOf('"', from).takeIf { it >= 0 } ?: return null
    return tag.substring(from, to)
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
}
