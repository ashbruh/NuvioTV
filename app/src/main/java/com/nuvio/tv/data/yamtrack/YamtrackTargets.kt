package com.nuvio.tv.data.yamtrack

import com.nuvio.tv.core.tracking.TrackingMediaKind
import com.nuvio.tv.core.tracking.TrackingMediaReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * What is needed to find an item in Yamtrack: a type, any of the IDs matching understands (IMDb,
 * TMDB, TVDB, MAL, AniList), and the episode. [YamtrackResolver] picks the entry the user already
 * tracks, so a show tracked as anime is recorded as anime and vice versa.
 */
internal data class YamtrackTarget(
    val isMovie: Boolean,
    val imdb: String? = null,
    val tmdb: Long? = null,
    val tvdb: String? = null,
    val mal: Long? = null,
    val anilist: Long? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val title: String? = null,
) {
    val label: String
        get() {
            val name = title?.takeIf(String::isNotBlank) ?: "Untitled"
            if (isMovie || episode == null) return name
            return if (season != null) "$name S${season}E$episode" else "$name E$episode"
        }

    val key: String
        get() = buildString {
            append(if (isMovie) "movie" else "episode")
            append(':')
            append(imdb ?: tmdb?.let { "tmdb$it" } ?: tvdb?.let { "tvdb$it" } ?: mal?.let { "mal$it" } ?: "anilist$anilist")
            if (!isMovie) append(":${season ?: 0}:$episode")
        }

    fun toJson(action: String, watchedAtIso: String? = null, idempotencyKey: String? = null): JsonObject = buildJsonObject {
        put("type", if (isMovie) "movie" else "episode")
        putJsonObject("ids") {
            imdb?.let { put("imdb", it) }
            tmdb?.let { put("tmdb", it) }
            tvdb?.let { put("tvdb", it) }
            mal?.let { put("mal", it) }
            anilist?.let { put("anilist", it) }
        }
        season?.let { put("season", it) }
        episode?.let { put("episode", it) }
        put("action", action)
        watchedAtIso?.let { put("watched_at", it) }
        idempotencyKey?.let { put("idempotency_key", it) }
    }
}

/** Turns Nuvio's media references into Yamtrack targets, mapping Kitsu/AniDB anime to MAL/AniList. */
internal object YamtrackTargets {
    private val lock = Mutex()
    private val armCache = mutableMapOf<String, Pair<Long?, Long?>>()
    private val animeSources = setOf("kitsu", "mal", "anilist", "anidb")

    suspend fun resolve(media: TrackingMediaReference): YamtrackTarget? {
        val catalogType = media.catalog?.contentType?.trim()?.lowercase()
        val isMovie = media.kind == TrackingMediaKind.MOVIE ||
            (media.episode == null && (catalogType == "movie" || catalogType == "film"))
        val anime = animeVideo(media.catalog?.videoId)
        val ids = media.ids

        // Anime addons (Kitsu, MAL…) number episodes per entry, which is how Yamtrack's anime
        // tracking counts them too, so send the anime ID and the absolute episode number.
        val animeEpisode = anime?.episode ?: media.episode?.number
        val hasStandardIds = !ids.imdb.isNullOrBlank() || ids.tmdb != null || !ids.tvdb.isNullOrBlank()
        if (!hasStandardIds || anime != null) {
            val (source, id) = when {
                anime != null -> anime.source to anime.id
                ids.mal != null -> "mal" to ids.mal
                ids.anilist != null -> "anilist" to ids.anilist
                ids.kitsu != null -> "kitsu" to ids.kitsu
                ids.anidb != null -> "anidb" to ids.anidb
                else -> return null
            }
            val (mal, anilist) = when (source) {
                "mal" -> id to ids.anilist
                "anilist" -> ids.mal to id
                else -> armIds(source, id) ?: return null
            }
            if (mal == null && anilist == null) return null
            if (!isMovie && animeEpisode == null) return null
            return YamtrackTarget(
                isMovie = isMovie,
                mal = mal,
                anilist = anilist,
                episode = if (isMovie) null else animeEpisode,
                title = media.title,
            )
        }

        val episode = media.episode
        if (!isMovie && episode == null) return null
        return YamtrackTarget(
            isMovie = isMovie,
            imdb = ids.imdb?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) },
            tmdb = ids.tmdb,
            tvdb = ids.tvdb?.trim()?.takeIf(String::isNotEmpty),
            // No MAL/AniList here: these episodes use TVDB-style season numbering, which would be
            // read as an absolute anime episode. The resolver maps the show to the user's anime
            // entry through the season mappings when that is how they track it.
            season = if (isMovie) null else (episode?.season ?: 1),
            episode = if (isMovie) null else episode?.number,
            title = media.title,
        ).takeIf { it.imdb != null || it.tmdb != null || it.tvdb != null }
    }

    private data class AnimeVideo(val source: String, val id: Long, val episode: Int)

    /** Anime addons use video IDs such as `kitsu:12345:7` (entry 12345, episode 7). */
    private fun animeVideo(videoId: String?): AnimeVideo? {
        val parts = videoId?.trim()?.split(':') ?: return null
        if (parts.size < 3) return null
        val source = parts[0].lowercase()
        if (source !in animeSources) return null
        val id = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
        val episode = parts[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return AnimeVideo(source, id, episode)
    }

    /** MAL and AniList IDs for a Kitsu or AniDB entry, from the ARM mapping service Nuvio already uses. */
    private suspend fun armIds(source: String, id: Long): Pair<Long?, Long?>? {
        val key = "$source:$id"
        lock.withLock { armCache[key] }?.let { return it }
        val body = try {
            httpGetText("${YamtrackConfig.ARM_BASE_URL}/ids?source=$source&id=$id&include=anilist,myanimelist")
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return null
        }
        val value = runCatching { yamtrackJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        fun long(name: String): Long? = (value[name] as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        val result = long("myanimelist") to long("anilist")
        if (result.first == null && result.second == null) return null
        lock.withLock {
            if (armCache.size >= 512) armCache.clear()
            armCache[key] = result
        }
        return result
    }
}
