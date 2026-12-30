package com.nuvio.tv.data.yamtrack

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Yamtrack is self-hosted, so there is no fixed API host: each profile stores the address of
 * its own server. Nuvio talks only to Yamtrack's official REST API (`/api/v1/`, Yamtrack 0.27+
 * with API_ENABLED=True); matching IDs to Yamtrack entries and recording watches happen here.
 */
object YamtrackConfig {
    const val OFFICIAL_PATH = "api/v1/"
    const val USER_AGENT = "NuvioTV-Yamtrack"
    const val PROJECT_URL = "https://github.com/FuzzyGrim/Yamtrack"
    const val ARM_BASE_URL = "https://arm.haglund.dev/api/v2"

    /** AniBridge's anime mappings, the same file Yamtrack's own Plex/Jellyfin webhooks use. */
    const val ANIME_MAPPINGS_URL = "https://github.com/anibridge/anibridge-mappings/releases/download/v3/mappings.min.json"
}

internal val yamtrackJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
internal data class YamtrackStoredAuth(
    val serverUrl: String? = null,
    val token: String? = null,
    val username: String? = null,
    val connectedAtEpochMs: Long? = null,
)

data class YamtrackAuthScope(
    val profileId: Int,
    val generation: Long,
)

enum class YamtrackAuthError {
    MISSING_FIELDS,
    INVALID_ADDRESS,
    NOT_YAMTRACK,
    API_DISABLED,
    BLOCKED_BY_PROXY,
    INTEGRATIONS_BLOCKED,
    INVALID_CREDENTIALS,
    INVALID_TOKEN,
    RATE_LIMITED,
    REQUEST_FAILED,
    AUTHORIZATION_REVOKED,
}

data class YamtrackAuthState(
    val scope: YamtrackAuthScope,
    val isAuthenticated: Boolean = false,
    val serverUrl: String? = null,
    val username: String? = null,
    val connectedAtEpochMs: Long? = null,
    val isBusy: Boolean = false,
    val error: YamtrackAuthError? = null,
    val lastScrobble: YamtrackActivity? = null,
)

/** The latest watch this profile sent to Yamtrack, shown on the settings card. */
data class YamtrackActivity(
    val title: String,
    val ok: Boolean,
    val atEpochMs: Long,
    val message: String? = null,
)

class YamtrackAuthException(val error: YamtrackAuthError) : Exception(error.name)

class YamtrackApiException(
    val status: Int,
    override val message: String? = null,
) : Exception(message ?: "Yamtrack request failed ($status)")

/**
 * Normalises what a user types as the server address: adds https:// when no scheme is given,
 * drops a trailing slash and any API path they may have pasted, and returns null for input that
 * cannot be an http(s) address.
 */
fun normalizeYamtrackServerUrl(input: String): String? {
    var value = input.trim()
    if (value.isEmpty()) return null
    if (!value.contains("://")) value = "https://$value"
    val scheme = value.substringBefore("://").lowercase()
    if (scheme != "http" && scheme != "https") return null
    var rest = value.substringAfter("://")
    rest = rest.substringBefore('?').substringBefore('#')
    val host = rest.substringBefore('/')
    if (host.isBlank() || host.any { it.isWhitespace() }) return null
    var path = rest.removePrefix(host).trimEnd('/')
    for (suffix in listOf("/api/ext/v1", "/api/v1", "/api")) {
        if (path.endsWith(suffix, ignoreCase = true)) {
            path = path.dropLast(suffix.length)
            break
        }
    }
    return "$scheme://$host$path"
}
