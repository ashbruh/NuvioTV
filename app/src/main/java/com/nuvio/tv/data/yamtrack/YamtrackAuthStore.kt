package com.nuvio.tv.data.yamtrack

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface YamtrackAuthPersistence {
    fun read(profileId: Int): String?
    fun write(profileId: Int, value: String?)
    fun clear()
}


/** One Yamtrack account per Nuvio profile, with the same scope/generation guard the other trackers use. */
class YamtrackAuthStore(
    private val persistence: YamtrackAuthPersistence,
    initialProfileId: Int = 1,
) {
    private val lock = Any()
    private var currentScope = YamtrackAuthScope(initialProfileId, 0)
    private var stored = load(initialProfileId)
    private var busy = false
    private var lastError: YamtrackAuthError? = null
    private var lastActivity: YamtrackActivity? = null
    private val mutableState = MutableStateFlow(stateFor())

    val state: StateFlow<YamtrackAuthState> = mutableState.asStateFlow()

    fun scope(): YamtrackAuthScope = synchronized(lock) { currentScope }

    fun isCurrent(scope: YamtrackAuthScope): Boolean = synchronized(lock) { currentScope == scope }

    fun checkScope(scope: YamtrackAuthScope) {
        if (!isCurrent(scope)) throw CancellationException("Yamtrack account changed")
    }

    /** The server address and token of the current profile, or null when it is not connected. */
    fun credentials(): Pair<String, String>? = synchronized(lock) {
        val url = stored.serverUrl?.takeIf(String::isNotBlank) ?: return@synchronized null
        val token = stored.token?.takeIf(String::isNotBlank) ?: return@synchronized null
        url to token
    }

    fun selectProfile(profileId: Int) = synchronized(lock) {
        if (currentScope.profileId == profileId) return@synchronized
        stored = load(profileId)
        currentScope = YamtrackAuthScope(profileId, currentScope.generation + 1)
        busy = false
        lastError = null
        lastActivity = null
        publish()
    }

    internal fun authorize(
        serverUrl: String,
        token: String,
        username: String?,
        connectedAtEpochMs: Long,
        scope: YamtrackAuthScope,
    ): Boolean = mutate(scope, advanceGeneration = true) {
        YamtrackStoredAuth(
            serverUrl = serverUrl,
            token = token.trim(),
            username = username?.trim()?.takeIf(String::isNotEmpty),
            connectedAtEpochMs = connectedAtEpochMs,
        )
    }

    fun setBusy(value: Boolean, scope: YamtrackAuthScope) = synchronized(lock) {
        if (currentScope != scope) return@synchronized
        busy = value
        publish()
    }

    fun setError(error: YamtrackAuthError?, scope: YamtrackAuthScope) = synchronized(lock) {
        if (currentScope != scope) return@synchronized
        lastError = error
        publish()
    }

    fun recordActivity(activity: YamtrackActivity, scope: YamtrackAuthScope) = synchronized(lock) {
        if (currentScope != scope) return@synchronized
        lastActivity = activity
        publish()
    }

    fun clearAuth(
        scope: YamtrackAuthScope = scope(),
        error: YamtrackAuthError? = null,
        expectedToken: String? = null,
    ): Boolean = synchronized(lock) {
        if (expectedToken != null && stored.token != expectedToken) return@synchronized false
        lastActivity = null
        mutate(scope, advanceGeneration = true, error = error) {
            // Keep the address so reconnecting only needs the credentials again.
            YamtrackStoredAuth(serverUrl = it.serverUrl)
        }
    }

    fun lastServerUrl(): String? = synchronized(lock) { stored.serverUrl }

    fun removeProfile(profileId: Int) = synchronized(lock) {
        persistence.write(profileId, null)
        if (currentScope.profileId == profileId) {
            currentScope = currentScope.copy(generation = currentScope.generation + 1)
            stored = YamtrackStoredAuth()
            busy = false
            lastError = null
            lastActivity = null
            publish()
        }
    }

    fun clearAllProfiles() = synchronized(lock) {
        persistence.clear()
        currentScope = currentScope.copy(generation = currentScope.generation + 1)
        stored = YamtrackStoredAuth()
        busy = false
        lastError = null
        lastActivity = null
        publish()
    }

    private fun mutate(
        scope: YamtrackAuthScope,
        advanceGeneration: Boolean = false,
        error: YamtrackAuthError? = null,
        transform: (YamtrackStoredAuth) -> YamtrackStoredAuth,
    ): Boolean = synchronized(lock) {
        if (currentScope != scope) return@synchronized false
        val value = transform(stored)
        val empty = value.serverUrl.isNullOrBlank() && value.token.isNullOrBlank()
        persistence.write(
            scope.profileId,
            if (empty) null else yamtrackJson.encodeToString(YamtrackStoredAuth.serializer(), value),
        )
        stored = value
        if (advanceGeneration) currentScope = currentScope.copy(generation = currentScope.generation + 1)
        lastError = error
        publish()
        true
    }

    private fun load(profileId: Int): YamtrackStoredAuth = runCatching {
        persistence.read(profileId)?.let { value ->
            yamtrackJson.decodeFromString(YamtrackStoredAuth.serializer(), value)
        }
    }.getOrNull() ?: YamtrackStoredAuth()

    private fun publish() {
        mutableState.value = stateFor()
    }

    private fun stateFor(): YamtrackAuthState {
        val authorized = !stored.token.isNullOrBlank() && !stored.serverUrl.isNullOrBlank()
        return YamtrackAuthState(
            scope = currentScope,
            isAuthenticated = authorized,
            serverUrl = stored.serverUrl,
            username = stored.username.takeIf { authorized },
            connectedAtEpochMs = stored.connectedAtEpochMs.takeIf { authorized },
            isBusy = busy,
            error = lastError,
            lastScrobble = lastActivity.takeIf { authorized },
        )
    }
}
