package com.nuvio.tv.data.yamtrack

import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tracking.TrackingCapability
import com.nuvio.tv.core.tracking.TrackingProvider
import com.nuvio.tv.core.tracking.TrackingProviderDescriptor
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingScrobbler
import com.nuvio.tv.data.remote.api.TmdbApi
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Yamtrack (self-hosted media tracker) for Nuvio TV.
 *
 * Records what you finish watching, and the watched marks you set by hand, in your Yamtrack,
 * through Yamtrack's official API (0.27 or newer, with `API_ENABLED=True`). Sign-in takes the
 * server address and either the API token from Yamtrack's settings or a username and password
 * (used once on Yamtrack's sign-in page to read the token). One account per Nuvio profile.
 */
@Singleton
class YamtrackRepository @Inject constructor(
    persistence: AndroidYamtrackAuthPersistence,
    private val profiles: ProfileManager,
    tmdbService: TmdbService,
    tmdbApi: TmdbApi,
) {
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val store = YamtrackAuthStore(persistence, profiles.activeProfileId.value)
    internal val api = YamtrackApiClient(store)
    val writes = YamtrackTrackingWrites(
        store,
        api,
        DefaultYamtrackIdLookup(api, tmdbService, tmdbApi),
        activeProfileId = { profiles.activeProfileId.value },
    )
    val authState: StateFlow<YamtrackAuthState> = store.state

    init {
        coroutineScope.launch {
            profiles.activeProfileId.collect { profileId ->
                if (store.scope().profileId != profileId) store.selectProfile(profileId)
            }
        }
    }

    fun lastServerUrl(): String? = store.lastServerUrl()

    /**
     * Signs the active profile in. Give a username and password, or leave the username empty and
     * pass the API token from Yamtrack's settings as [secret].
     */
    suspend fun connect(serverInput: String, username: String, secret: String): Boolean {
        val scope = store.scope()
        val user = username.trim()
        val pass = secret.trim().takeIf { user.isEmpty() } ?: secret
        if (serverInput.isBlank() || pass.isBlank()) {
            store.setError(YamtrackAuthError.MISSING_FIELDS, scope)
            return false
        }
        val serverUrl = normalizeYamtrackServerUrl(serverInput) ?: run {
            store.setError(YamtrackAuthError.INVALID_ADDRESS, scope)
            return false
        }
        store.setBusy(true, scope)
        try {
            when (api.checkServer(serverUrl)) {
                YamtrackServerCheck.OK -> Unit
                YamtrackServerCheck.API_DISABLED -> return fail(YamtrackAuthError.API_DISABLED, scope)
                YamtrackServerCheck.BLOCKED_BY_PROXY -> return fail(YamtrackAuthError.BLOCKED_BY_PROXY, scope)
                YamtrackServerCheck.NOT_YAMTRACK -> return fail(YamtrackAuthError.NOT_YAMTRACK, scope)
                YamtrackServerCheck.UNREACHABLE -> return fail(YamtrackAuthError.REQUEST_FAILED, scope)
            }
            val (token, name) = if (user.isNotEmpty()) {
                api.exchangePassword(serverUrl, user, pass)
            } else {
                if (!api.verifyToken(serverUrl, pass)) return fail(YamtrackAuthError.INVALID_TOKEN, scope)
                pass to null
            }
            if (!store.isCurrent(scope)) return false
            return store.authorize(serverUrl, token, name ?: user.takeIf(String::isNotEmpty), System.currentTimeMillis(), scope)
        } catch (error: CancellationException) {
            throw error
        } catch (error: YamtrackAuthException) {
            return fail(error.error, scope)
        } catch (_: Exception) {
            return fail(YamtrackAuthError.REQUEST_FAILED, scope)
        } finally {
            store.setBusy(false, store.scope())
        }
    }

    private fun fail(error: YamtrackAuthError, scope: YamtrackAuthScope): Boolean {
        store.setError(error, scope)
        return false
    }

    fun clearError() {
        store.setError(null, store.scope())
    }

    fun disconnect() {
        store.clearAuth(store.scope())
    }

    /** Called when a Nuvio profile is deleted. */
    fun removeStoredProfile(profileId: Int) {
        store.removeProfile(profileId)
    }
}

@Singleton
class YamtrackTrackingProvider @Inject constructor(
    repository: YamtrackRepository,
    profiles: ProfileManager,
) : TrackingProvider {
    override val descriptor = TrackingProviderDescriptor(
        TrackingProviderId.YAMTRACK,
        "Yamtrack",
        setOf(TrackingCapability.AUTHENTICATION, TrackingCapability.WATCHED_WRITE, TrackingCapability.SCROBBLE),
    )
    override val scrobbler: TrackingScrobbler = repository.writes
    override val isAuthenticated: StateFlow<Boolean> =
        combine(repository.authState, profiles.activeProfileId) { state, profileId ->
            state.isAuthenticated && state.scope.profileId == profileId
        }.stateIn(
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            SharingStarted.Eagerly,
            repository.authState.value.isAuthenticated &&
                repository.authState.value.scope.profileId == profiles.activeProfileId.value,
        )
}
