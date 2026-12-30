@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.nuvio.tv.data.yamtrack

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.remote.api.TmdbApi
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/*
 * Matching Nuvio's IDs to Yamtrack entries and recording watches, on Yamtrack's official API.
 *
 * Streaming apps name titles by IMDb/TMDB IDs plus season and episode, while Yamtrack tracks shows
 * by TMDB ID and anime by MAL or AniList ID. The rules are the ones the ashbruh/Yamtrack fork's
 * server used: prefer whatever the user already tracks (a show tracked as a TV show stays a TV
 * show even if it is an anime), then fall back to AniBridge's anime mappings, the same file
 * Yamtrack's Plex/Jellyfin webhooks use.
 */

/** The Yamtrack media an external ID points to. */
internal data class YamtrackMatch(
    val mediaType: String, // "movie", "tv" or "anime"
    val source: String, // "tmdb", "mal" or "anilist"
    val mediaId: String,
    val season: Int? = null,
    val episode: Int? = null,
)

/** ID lookups outside Yamtrack (TMDB and the anime mappings); replaced in tests. */
internal interface YamtrackIdLookup {
    suspend fun tmdbFromImdb(imdb: String, isMovie: Boolean): Long?
    suspend fun tmdbFromTvdb(tvdb: String, isMovie: Boolean): Long?
    suspend fun animeMappings(): YamtrackAnimeMappings?
}

/** Nuvio TV's TMDB client and AniBridge. */
internal class DefaultYamtrackIdLookup(
    private val api: YamtrackApiClient,
    private val tmdbService: TmdbService,
    private val tmdbApi: TmdbApi,
) : YamtrackIdLookup {
    private val lock = Mutex()
    private var mappings: YamtrackAnimeMappings? = null
    private var loadedAt: Instant? = null
    private var failedAt: Instant? = null

    override suspend fun tmdbFromImdb(imdb: String, isMovie: Boolean): Long? =
        tmdbService.imdbToTmdb(imdb, if (isMovie) "movie" else "series")?.toLong()

    override suspend fun tmdbFromTvdb(tvdb: String, isMovie: Boolean): Long? {
        val response = try {
            tmdbApi.findByExternalId(tvdb, BuildConfig.TMDB_API_KEY, "tvdb_id")
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return null
        }
        val body = response.body() ?: return null
        val results = if (isMovie) body.movieResults else body.tvResults
        return results?.firstOrNull()?.id?.toLong()
    }

    /** Downloaded when first needed (about 9 MB), kept as a small index for a day. */
    override suspend fun animeMappings(): YamtrackAnimeMappings? = lock.withLock {
        val now = Clock.System.now()
        mappings?.let { current -> if (loadedAt?.let { now - it < MAPPINGS_TTL } == true) return current }
        if (failedAt?.let { now - it < RETRY_AFTER } == true) return mappings
        val loaded = try {
            YamtrackAnimeMappings.parse(api.download(YamtrackConfig.ANIME_MAPPINGS_URL, MAPPINGS_MAX_BYTES))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (loaded == null) {
            failedAt = now
            return mappings
        }
        mappings = loaded
        loadedAt = now
        loaded
    }

    private companion object {
        val MAPPINGS_TTL: Duration = 24.hours
        val RETRY_AFTER: Duration = 1.hours
        const val MAPPINGS_MAX_BYTES = 32 * 1024 * 1024
    }
}

/**
 * AniBridge mappings, reduced to what matching needs: for TMDB/TVDB/IMDb descriptors (and MAL /
 * AniList entries, for their twins), the MAL and AniList entries they map to with episode ranges.
 */
internal class YamtrackAnimeMappings(private val index: Map<String, Map<String, Map<String, String>>>) {

    /** `{"mal": (id, episode), "anilist": (id, episode)}` for a descriptor such as `tmdb_show:1396:s1`. */
    fun animeTargets(descriptor: String, episode: Int? = null): Map<String, Pair<String, Int?>> {
        val found = mutableMapOf<String, Pair<String, Int?>>()
        for ((target, ranges) in index[descriptor].orEmpty()) {
            val prefix = target.substringBefore(':')
            if (prefix !in ANIME_SOURCES || prefix in found) continue
            val mediaId = target.substringAfter(':').substringBefore(',').substringBefore(':')
            if (mediaId.isEmpty() || !mediaId.all(Char::isDigit)) continue
            if (episode == null) {
                found[prefix] = mediaId to null
                continue
            }
            mapEpisodeNumber(ranges, episode)?.let { found[prefix] = mediaId to it }
        }
        return found
    }

    companion object {
        private val ANIME_SOURCES = setOf("mal", "anilist")
        private val KEPT_DESCRIPTORS = setOf("tmdb_show", "tmdb_movie", "imdb_movie", "tvdb_show", "mal", "anilist")

        fun parse(text: String): YamtrackAnimeMappings? {
            val root = runCatching { yamtrackJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            val index = HashMap<String, Map<String, Map<String, String>>>()
            for ((descriptor, value) in root) {
                if (descriptor.substringBefore(':') !in KEPT_DESCRIPTORS) continue
                val targets = value as? JsonObject ?: continue
                val kept = HashMap<String, Map<String, String>>()
                for ((target, ranges) in targets) {
                    if (target.substringBefore(':') !in ANIME_SOURCES) continue
                    kept[target] = (ranges as? JsonObject)
                        ?.mapNotNull { (from, to) -> (to as? JsonPrimitive)?.contentOrNull?.let { from to it } }
                        ?.toMap()
                        .orEmpty()
                }
                if (kept.isNotEmpty()) index[descriptor] = kept
            }
            return YamtrackAnimeMappings(index)
        }

        /** Maps a source episode number through AniBridge ranges ("1-12": "13-24", "1-": "1-|2" ...). */
        fun mapEpisodeNumber(ranges: Map<String, String>, episode: Int): Int? {
            if (ranges.isEmpty()) return episode
            for ((sourceRange, targetRange) in ranges) {
                val (start, end) = parseRange(sourceRange) ?: continue
                if (episode < start) continue
                if (end != null && episode > end) continue
                return mapTarget(targetRange, episode - start)
            }
            return null
        }

        private fun mapTarget(targetRange: String, offset: Int): Int? {
            val ranges = targetRange.substringBefore('|')
            val ratio = targetRange.substringAfter('|', "").toIntOrNull()
            if (ratio != null) {
                val (start, _) = parseRange(ranges.split(',').first()) ?: return null
                return if (ratio > 0) start + ((offset + 1) * ratio) - 1 else start + ((offset + 1) / kotlin.math.abs(ratio))
            }
            var remaining = offset
            for (part in ranges.split(',')) {
                val (start, end) = parseRange(part) ?: return null
                if (end == null) return start + remaining
                val length = end - start + 1
                if (remaining < length) return start + remaining
                remaining -= length
            }
            return null
        }

        private fun parseRange(text: String): Pair<Int, Int?>? {
            val value = text.trim()
            if ('-' !in value) return value.toIntOrNull()?.let { it to it }
            val start = value.substringBefore('-').toIntOrNull() ?: return null
            val endText = value.substringAfter('-')
            return start to (if (endText.isEmpty()) null else endText.toIntOrNull() ?: return null)
        }
    }
}

/** Finds the Yamtrack entry for a [YamtrackTarget]; null when nothing matches. */
internal class YamtrackResolver(
    private val api: YamtrackApiClient,
    private val lookup: YamtrackIdLookup,
) {
    suspend fun resolve(scope: YamtrackAuthScope, target: YamtrackTarget): YamtrackMatch? {
        directAnime(scope, target)?.let { return it }
        return if (target.isMovie) resolveMovie(scope, target) else resolveShow(scope, target)
    }

    /** IDs that are already MAL / AniList IDs (anime addons). */
    private suspend fun directAnime(scope: YamtrackAuthScope, target: YamtrackTarget): YamtrackMatch? {
        val mal = target.mal?.toString()
        val anilist = target.anilist?.toString()
        if (mal == null && anilist == null) return null
        val episode = if (target.isMovie) 1 else target.episode
        val candidates = mutableMapOf<String, Pair<String, Int?>>()
        mal?.let { candidates["mal"] = it to episode }
        anilist?.let { candidates["anilist"] = it to episode }
        if (mal == null || anilist == null) {
            // Also offer the twin entry, in case the user tracks it from the other source.
            val descriptor = if (mal != null) "mal:$mal" else "anilist:$anilist"
            lookup.animeMappings()?.animeTargets(descriptor)?.forEach { (source, value) ->
                if (source !in candidates) candidates[source] = value.first to episode
            }
        }
        val (source, choice) = trackedAnime(scope, candidates) ?: preferredAnime(candidates) ?: return null
        return YamtrackMatch("anime", source, choice.first, null, choice.second)
    }

    private suspend fun resolveMovie(scope: YamtrackAuthScope, target: YamtrackTarget): YamtrackMatch? {
        val tmdb = target.tmdb
            ?: target.imdb?.let { lookup.tmdbFromImdb(it, isMovie = true) }
            ?: target.tvdb?.let { lookup.tmdbFromTvdb(it, isMovie = true) }
        val tracksMovie = tmdb != null && isTracked(scope, "movie/tmdb/$tmdb/")
        var candidates: Map<String, Pair<String, Int?>> = emptyMap()
        if (!tracksMovie && animeEnabled(scope)) {
            val mappings = lookup.animeMappings()
            if (mappings != null) {
                if (tmdb != null) candidates = mappings.animeTargets("tmdb_movie:$tmdb", 1)
                if (candidates.isEmpty() && target.imdb != null) candidates = mappings.animeTargets("imdb_movie:${target.imdb}", 1)
            }
        }
        trackedAnime(scope, candidates)?.let { (source, choice) -> return YamtrackMatch("anime", source, choice.first, null, 1) }
        if (tmdb != null) return YamtrackMatch("movie", "tmdb", tmdb.toString())
        preferredAnime(candidates)?.let { (source, choice) -> return YamtrackMatch("anime", source, choice.first, null, 1) }
        return null
    }

    private suspend fun resolveShow(scope: YamtrackAuthScope, target: YamtrackTarget): YamtrackMatch? {
        val tmdb = target.tmdb
            ?: target.imdb?.let { lookup.tmdbFromImdb(it, isMovie = false) }
            ?: target.tvdb?.let { lookup.tmdbFromTvdb(it, isMovie = false) }
            ?: return null
        val season = target.season
        val episode = target.episode
        val tvMatch = YamtrackMatch("tv", "tmdb", tmdb.toString(), season, episode)
        if (season == null || isTracked(scope, "tv/tmdb/$tmdb/") || !animeEnabled(scope)) return tvMatch

        val mappings = lookup.animeMappings() ?: return tvMatch
        var candidates = mappings.animeTargets("tmdb_show:$tmdb:s$season", episode)
        if (candidates.isEmpty()) {
            val tvdb = target.tvdb ?: tvdbOfShow(scope, tmdb)
            if (tvdb != null) candidates = mappings.animeTargets("tvdb_show:$tvdb:s$season", episode)
        }
        val (source, choice) = trackedAnime(scope, candidates) ?: preferredAnime(candidates) ?: return tvMatch
        return YamtrackMatch("anime", source, choice.first, null, choice.second)
    }

    private suspend fun trackedAnime(
        scope: YamtrackAuthScope,
        candidates: Map<String, Pair<String, Int?>>,
    ): Pair<String, Pair<String, Int?>>? {
        for (source in listOf("mal", "anilist")) {
            val candidate = candidates[source] ?: continue
            if (isTracked(scope, "anime/$source/${candidate.first}/")) return source to candidate
        }
        return null
    }

    /** Untracked anime: MAL first (Yamtrack's default anime source). */
    private fun preferredAnime(candidates: Map<String, Pair<String, Int?>>): Pair<String, Pair<String, Int?>>? =
        listOf("mal", "anilist").firstNotNullOfOrNull { source -> candidates[source]?.let { source to it } }

    private suspend fun isTracked(scope: YamtrackAuthScope, mediaPath: String): Boolean {
        val detail = try {
            api.getJson(scope, "media/$mediaPath")
        } catch (_: YamtrackApiException) {
            null // The provider doesn't know this ID: nothing to track.
        } ?: return false
        return detail.bool("tracked") == true || detail.array("consumptions").isNotEmpty()
    }

    /** Whether the user tracks anime at all (Yamtrack's own resolver checked the anime setting). */
    private suspend fun animeEnabled(scope: YamtrackAuthScope): Boolean {
        cachedAnimeEnabled?.let { (generation, value) -> if (generation == scope.generation) return value }
        val page = api.getJson(scope, "media/anime/?limit=1")
        val total = ((page?.get("pagination") as? JsonObject)?.get("total") as? JsonPrimitive)?.intOrNull ?: 0
        return (total > 0).also { cachedAnimeEnabled = scope.generation to it }
    }

    private var cachedAnimeEnabled: Pair<Long, Boolean>? = null

    private suspend fun tvdbOfShow(scope: YamtrackAuthScope, tmdb: Long): String? {
        val details = api.getJson(scope, "media/tv/tmdb/$tmdb/")?.get("details") as? JsonObject ?: return null
        return (details["tvdb_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
    }
}

/** Records (or undoes) a watch of a matched entry the way Yamtrack's own tracking does. */
internal class YamtrackRecorder(private val api: YamtrackApiClient) {

    suspend fun record(
        scope: YamtrackAuthScope,
        match: YamtrackMatch,
        watched: Boolean,
        watchedAt: Instant?,
    ): YamtrackRecordResult {
        val now = Clock.System.now()
        val time = watchedAt ?: Instant.fromEpochSeconds(now.epochSeconds - now.epochSeconds % 60)
        return when (match.mediaType) {
            "tv" -> episode(scope, match, watched, time)
            "movie" -> movie(scope, match, watched, time)
            else -> anime(scope, match, watched, time)
        }
    }

    private suspend fun episode(scope: YamtrackAuthScope, match: YamtrackMatch, watched: Boolean, time: Instant): YamtrackRecordResult {
        val season = match.season ?: return YamtrackRecordResult.NOT_FOUND
        val number = match.episode ?: return YamtrackRecordResult.NOT_FOUND
        val path = "media/tv/${match.source}/${match.mediaId}/$season/$number/"
        val latest = api.getJson(scope, path)?.consumptions()?.maxByOrNull { it.endDate ?: Instant.DISTANT_PAST }
        if (!watched) {
            val id = latest?.id ?: return YamtrackRecordResult.NOTHING_TO_REMOVE
            return checked(api.call(scope, HttpMethod.Delete, "${path}history/$id/"), YamtrackRecordResult.REMOVED)
        }
        if (latest?.endDate?.let { (time - it).absoluteValue < DUPLICATE_WINDOW } == true) return YamtrackRecordResult.DUPLICATE
        val body = buildJsonObject {
            put("source", match.source)
            put("media_id", match.mediaId)
            put("season_number", season)
            put("episode_number", number)
            put("end_date", time.toString())
        }
        return checked(api.call(scope, HttpMethod.Post, "media/episode/", body), YamtrackRecordResult.RECORDED)
    }

    private suspend fun movie(scope: YamtrackAuthScope, match: YamtrackMatch, watched: Boolean, time: Instant): YamtrackRecordResult {
        val path = "media/movie/${match.source}/${match.mediaId}/"
        val current = api.getJson(scope, path)?.consumptions()?.latestCreated()
        if (!watched) {
            if (current == null || current.status != COMPLETED) return YamtrackRecordResult.NOTHING_TO_REMOVE
            val body = buildJsonObject {
                put("status", IN_PROGRESS)
                put("end_date", kotlinx.serialization.json.JsonNull)
            }
            return checked(api.call(scope, HttpMethod.Patch, "${path}history/${current.id}/", body), YamtrackRecordResult.REMOVED)
        }
        if (current != null && current.status == COMPLETED) {
            if (current.endDate?.let { (time - it).absoluteValue < DUPLICATE_WINDOW } == true) return YamtrackRecordResult.DUPLICATE
            // A finished movie watched again is a rewatch: a new entry.
            return create(scope, "movie", match, COMPLETED, progress = null, start = time, end = time)
        }
        if (current != null) {
            val body = buildJsonObject {
                put("status", COMPLETED)
                put("end_date", time.toString())
                if (current.startDate == null) put("start_date", time.toString())
            }
            return checked(api.call(scope, HttpMethod.Patch, "${path}history/${current.id}/", body), YamtrackRecordResult.RECORDED)
        }
        return create(scope, "movie", match, COMPLETED, progress = null, start = time, end = time)
    }

    private suspend fun anime(scope: YamtrackAuthScope, match: YamtrackMatch, watched: Boolean, time: Instant): YamtrackRecordResult {
        val episode = match.episode ?: 1
        val path = "media/anime/${match.source}/${match.mediaId}/"
        val detail = api.getJson(scope, path)
        val current = detail?.consumptions()?.latestCreated()

        if (!watched) {
            if (current == null || (current.progress ?: 0) < episode) return YamtrackRecordResult.NOTHING_TO_REMOVE
            val body = buildJsonObject {
                put("progress", episode - 1)
                put("status", IN_PROGRESS)
                put("end_date", kotlinx.serialization.json.JsonNull)
            }
            return checked(api.call(scope, HttpMethod.Patch, "${path}history/${current.id}/", body), YamtrackRecordResult.REMOVED)
        }

        val maxProgress = (detail?.get("max_progress") as? JsonPrimitive)?.intOrNull
        val finished = maxProgress != null && maxProgress > 0 && episode >= maxProgress
        if (current == null) {
            return create(
                scope, "anime", match,
                status = if (finished) COMPLETED else IN_PROGRESS,
                progress = if (finished) maxProgress else episode,
                start = time,
                end = if (finished) time else null,
            )
        }
        // Already at or past this episode (rewatches of anime aren't recorded).
        if (current.status == COMPLETED || (current.progress ?: 0) >= episode) return YamtrackRecordResult.DUPLICATE
        val body = buildJsonObject {
            put("progress", episode)
            if (finished) {
                put("status", COMPLETED)
                put("end_date", time.toString())
            } else if (current.status != IN_PROGRESS) {
                // Planning / paused / dropped: watching an episode resumes it.
                put("status", IN_PROGRESS)
            }
            if (current.startDate == null) put("start_date", time.toString())
        }
        return checked(api.call(scope, HttpMethod.Patch, "${path}history/${current.id}/", body), YamtrackRecordResult.RECORDED)
    }

    private suspend fun create(
        scope: YamtrackAuthScope,
        mediaType: String,
        match: YamtrackMatch,
        status: Int,
        progress: Int?,
        start: Instant?,
        end: Instant?,
    ): YamtrackRecordResult {
        val body = buildJsonObject {
            put("source", match.source)
            put("media_id", match.mediaId)
            put("status", status)
            progress?.let { put("progress", it) }
            start?.let { put("start_date", it.toString()) }
            end?.let { put("end_date", it.toString()) }
        }
        return checked(api.call(scope, HttpMethod.Post, "media/$mediaType/", body), YamtrackRecordResult.RECORDED)
    }

    private fun checked(response: YamtrackResponse, success: YamtrackRecordResult): YamtrackRecordResult = when {
        response.isSuccess -> success
        response.status == 404 -> YamtrackRecordResult.NOT_FOUND
        else -> throw YamtrackApiException(response.status, response.errorMessage() ?: "Yamtrack did not accept this watch")
    }

    private companion object {
        // Official status codes: 0 Planning, 1 In progress, 2 Paused, 3 Completed, 4 Dropped.
        const val IN_PROGRESS = 1
        const val COMPLETED = 3

        /** A second watch of the same episode or movie within this window is a duplicate. */
        val DUPLICATE_WINDOW: Duration = 3.hours
    }
}

internal enum class YamtrackRecordResult { RECORDED, DUPLICATE, REMOVED, NOTHING_TO_REMOVE, NOT_FOUND }

/** One consumption (watch) of a media detail response. */
internal data class YamtrackConsumption(
    val id: Long,
    val status: Int?,
    val progress: Int?,
    val created: Instant?,
    val startDate: Instant?,
    val endDate: Instant?,
)

internal fun JsonObject.consumptions(): List<YamtrackConsumption> = array("consumptions").mapNotNull { element ->
    val entry = element as? JsonObject ?: return@mapNotNull null
    val id = (entry["consumption_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return@mapNotNull null
    YamtrackConsumption(
        id = id,
        status = (entry["status"] as? JsonPrimitive)?.intOrNull,
        progress = (entry["progress"] as? JsonPrimitive)?.intOrNull,
        created = entry.instant("created"),
        startDate = entry.instant("start_date"),
        endDate = entry.instant("end_date"),
    )
}

/** Yamtrack's "latest entry" is the newest one created. */
internal fun List<YamtrackConsumption>.latestCreated(): YamtrackConsumption? =
    maxWithOrNull(compareBy<YamtrackConsumption> { it.created ?: Instant.DISTANT_PAST }.thenBy { it.id })

private fun JsonObject.array(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

private fun JsonObject.instant(key: String): Instant? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }
