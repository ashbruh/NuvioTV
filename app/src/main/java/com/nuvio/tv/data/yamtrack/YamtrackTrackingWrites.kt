@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.nuvio.tv.data.yamtrack

import android.util.Log
import com.nuvio.tv.core.tracking.TRACKING_COMPLETION_BAR_PERCENT
import com.nuvio.tv.core.tracking.TrackingHistoryItem
import com.nuvio.tv.core.tracking.TrackingHistoryWriter
import com.nuvio.tv.core.tracking.TrackingMediaReference
import com.nuvio.tv.core.tracking.TrackingMutationResult
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingScrobbleAction
import com.nuvio.tv.core.tracking.TrackingScrobbleEvent
import com.nuvio.tv.core.tracking.TrackingScrobbler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Sends watches to Yamtrack.
 *
 * Yamtrack has no "watching now" state, so of the player's scrobbles only a stop past the
 * completion point matters: it records the movie or episode as watched, through Yamtrack's
 * official API (see YamtrackMatching.kt). Marks made by hand in Nuvio arrive through the history
 * writer (see [YamtrackWatchedSyncAdapter]).
 */
class YamtrackTrackingWrites internal constructor(
    private val store: YamtrackAuthStore,
    private val api: YamtrackApiClient,
    lookup: YamtrackIdLookup,
    private val activeProfileId: () -> Int,
) : TrackingScrobbler, TrackingHistoryWriter {
    override val providerId = TrackingProviderId.YAMTRACK
    private val writeLock = Mutex()
    private val resolver = YamtrackResolver(api, lookup)
    private val recorder = YamtrackRecorder(api)

    /** Playbacks already recorded (key -> when), so a playback that ends twice counts once. */
    private val recentPlaybacks = LinkedHashMap<String, Long>()

    override suspend fun scrobble(action: TrackingScrobbleAction, event: TrackingScrobbleEvent) {
        if (action != TrackingScrobbleAction.STOP) return
        val profileId = activeProfileId()
        val percent = event.progressPercent.coerceIn(0.0, 100.0)
        val reachedCredits = event.contentEndPercent?.let { percent >= it } == true
        if (percent < TRACKING_COMPLETION_BAR_PERCENT && !reachedCredits) return
        val scope = scope(profileId)
        val target = YamtrackTargets.resolve(event.media)
        if (target == null) {
            note(scope, event.media.title ?: "Unknown title", ok = false, message = "No ID Yamtrack understands")
            return
        }
        // The same playback can end more than once (stop, resume, stop): one watch per playback.
        val idempotencyKey = event.playbackId.takeIf { it != 0L }?.let { "nuvio:$it:${target.key}" }
        writeLock.withLock { send(scope, target, "watched", watchedAtIso = null, idempotencyKey = idempotencyKey) }
    }

    override suspend fun addToHistory(profileId: Int, items: Collection<TrackingHistoryItem>): TrackingMutationResult {
        val scope = scope(profileId)
        var notFound = 0
        writeLock.withLock {
            items.forEach { item ->
                val target = YamtrackTargets.resolve(item.media)
                if (target == null || !send(scope, target, "watched", item.watchedAtEpochMs?.let(::iso), null)) {
                    notFound += 1
                }
            }
        }
        return TrackingMutationResult(attemptedCount = items.size, notFoundCount = notFound)
    }

    override suspend fun removeFromHistory(
        profileId: Int,
        items: Collection<TrackingMediaReference>,
    ): TrackingMutationResult {
        val scope = scope(profileId)
        var notFound = 0
        writeLock.withLock {
            items.forEach { media ->
                val target = YamtrackTargets.resolve(media)
                if (target == null || !send(scope, target, "unwatched", null, null)) notFound += 1
            }
        }
        return TrackingMutationResult(attemptedCount = items.size, notFoundCount = notFound)
    }

    /** Returns false when Yamtrack could not match the item; throws on connection or auth failures. */
    private suspend fun send(
        scope: YamtrackAuthScope,
        target: YamtrackTarget,
        action: String,
        watchedAtIso: String?,
        idempotencyKey: String?,
    ): Boolean {
        val watched = action == "watched"
        if (idempotencyKey != null && alreadyRecorded(idempotencyKey)) {
            note(scope, target.label, ok = true, message = "Already recorded")
            return true
        }
        val result = try {
            val match = resolver.resolve(scope, target)
            if (match == null) {
                YamtrackRecordResult.NOT_FOUND
            } else {
                recorder.record(scope, match, watched, watchedAtIso?.let { runCatching { Instant.parse(it) }.getOrNull() })
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            note(scope, target.label, ok = false, message = (error as? YamtrackApiException)?.message ?: "Could not reach Yamtrack")
            throw error
        }
        if (result == YamtrackRecordResult.NOT_FOUND) {
            Log.w("Yamtrack", "Yamtrack $action ${target.key}: no match")
            note(scope, target.label, ok = false, message = "Yamtrack could not match this item")
            return false
        }
        if (idempotencyKey != null) remember(idempotencyKey)
        if (watched) {
            note(scope, target.label, ok = true, message = if (result == YamtrackRecordResult.DUPLICATE) "Already recorded" else null)
        }
        return true
    }

    private fun alreadyRecorded(key: String): Boolean {
        val now = Clock.System.now().toEpochMilliseconds()
        recentPlaybacks.entries.removeAll { now - it.value > PLAYBACK_MEMORY_MS }
        return key in recentPlaybacks
    }

    private fun remember(key: String) {
        recentPlaybacks[key] = Clock.System.now().toEpochMilliseconds()
        while (recentPlaybacks.size > 256) recentPlaybacks.remove(recentPlaybacks.keys.first())
    }

    private fun note(scope: YamtrackAuthScope, title: String, ok: Boolean, message: String?) {
        store.recordActivity(YamtrackActivity(title, ok, Clock.System.now().toEpochMilliseconds(), message), scope)
    }

    private fun scope(profileId: Int): YamtrackAuthScope = store.scope().also {
        if (it.profileId != profileId) throw CancellationException("Yamtrack profile changed")
    }

    private fun iso(epochMs: Long): String = Instant.fromEpochMilliseconds(epochMs).toString()

    private companion object {
        const val PLAYBACK_MEMORY_MS = 24L * 60 * 60 * 1000
    }
}
