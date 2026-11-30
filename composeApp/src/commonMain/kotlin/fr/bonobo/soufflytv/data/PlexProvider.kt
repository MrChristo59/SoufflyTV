package fr.bonobo.soufflytv.data

import fr.bonobo.soufflytv.model.Category
import fr.bonobo.soufflytv.model.Channel
import fr.bonobo.soufflytv.model.ItemType
import fr.bonobo.soufflytv.model.MovieInfo
import fr.bonobo.soufflytv.model.Season
import fr.bonobo.soufflytv.model.Section
import fr.bonobo.soufflytv.model.SeriesInfo
import fr.bonobo.soufflytv.model.Source
import fr.bonobo.soufflytv.model.StreamRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.roundToInt

/**
 * Fournisseur Plex Media Server :
 * - bibliothèques Films et Séries (/library/sections)
 * - lecture Direct Play via Media[0].Part[0].key
 * - synchronisation de la reprise et du statut « vu » (/:/timeline, /:/scrobble)
 */
class PlexProvider(
    private val source: Source.Plex,
    private val http: HttpClient,
) : IptvProvider {

    override val sections: List<Section> = listOf(Section.MOVIES, Section.SERIES)

    private val base = normalizeUrl(source.server).trimEnd('/')
    private val encodedToken = source.token.encodeURLParameter()

    private val sectionsMutex = Mutex()
    private var cachedSections: Map<Section, List<Category>>? = null

    private val libraryMutex = Mutex()
    private val libraryCache = HashMap<String, List<Channel>>()

    private val movieCache = HashMap<String, MovieInfo>()
    private val seriesCache = HashMap<String, SeriesInfo>()
    private val viewOffsets = HashMap<String, Long>()
    private val scrobbled = HashSet<String>()

    private fun imageUrl(path: String?): String? {
        val p = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val full = when {
            p.startsWith("http://", ignoreCase = true) || p.startsWith("https://", ignoreCase = true) -> p
            p.startsWith("/") -> "$base$p"
            else -> "$base/$p"
        }
        return appendToken(full)
    }

    private fun appendToken(url: String): String {
        if (url.contains("X-Plex-Token=", ignoreCase = true)) return url
        val sep = if ('?' in url) '&' else '?'
        return "$url${sep}X-Plex-Token=$encodedToken"
    }

    private suspend fun getJson(path: String, params: List<Pair<String, String>> = emptyList()): JsonObject {
        val url = if (path.startsWith("http://") || path.startsWith("https://")) path else "$base$path"
        val response = http.get(url) {
            plexHeaders(source.clientId, source.token)
            params.forEach { (k, v) -> parameter(k, v) }
        }
        if (response.status.value == 401) {
            throw IptvException("Token Plex refusé (401) : reconnecte ton compte Plex")
        }
        if (!response.status.isSuccess()) {
            throw IptvException("Le serveur Plex répond ${response.status.value}")
        }
        val text = response.bodyAsText()
        return withContext(Dispatchers.Default) {
            LenientJson.parseToJsonElement(text) as? JsonObject
                ?: throw IptvException("Réponse Plex illisible")
        }
    }

    // ---------- Bibliothèques (catégories) ----------

    private suspend fun ensureSections(): Map<Section, List<Category>> {
        cachedSections?.let { return it }
        return sectionsMutex.withLock {
            cachedSections?.let { return@withLock it }
            val json = getJson("/library/sections")
            val parsed = parsePlexSections(json)
            cachedSections = parsed
            parsed
        }
    }

    override suspend fun categories(section: Section): List<Category> =
        ensureSections()[section].orEmpty()

    // ---------- Films & Séries ----------

    override suspend fun channels(section: Section, categoryId: String?): List<Channel> {
        val libs = if (categoryId != null) {
            listOf(Category(categoryId, ""))
        } else {
            categories(section)
        }
        if (libs.isEmpty()) return emptyList()
        val itemType = if (section == Section.SERIES) ItemType.SERIES else ItemType.MOVIE
        val result = ArrayList<Channel>()
        for (lib in libs) {
            val cached = libraryMutex.withLock { libraryCache[lib.id] }
            val items = if (cached != null) {
                cached
            } else {
                val json = getJson("/library/sections/${lib.id}/all")
                val parsed = withContext(Dispatchers.Default) {
                    parsePlexMediaItems(json, lib.id, itemType, ::imageUrl)
                }
                libraryMutex.withLock {
                    libraryCache[lib.id] = parsed.channels
                    viewOffsets.putAll(parsed.offsets)
                }
                parsed.channels
            }
            result += items
        }
        return result
    }

    // ---------- Résolution Direct Play ----------

    override suspend fun resolve(channel: Channel): StreamRequest {
        val partKey = if (channel.stream.startsWith("/")) {
            channel.stream
        } else {
            val ratingKey = channel.stream.removePrefix("plex:")
            val json = getJson("/library/metadata/$ratingKey")
            val meta = json.mediaMetadata().firstOrNull()
                ?: throw IptvException("Média Plex introuvable")
            meta.firstPartKey() ?: throw IptvException("Aucun fichier lisible trouvé sur Plex")
        }
        val url = appendToken("$base$partKey")
        return StreamRequest(
            url = url,
            title = channel.name,
            headers = mapOf(
                "X-Plex-Token" to source.token,
                "X-Plex-Client-Identifier" to source.clientId.ifBlank { "soufflytv" },
            ),
        )
    }

    // ---------- Fiches film & série ----------

    override suspend fun movieInfo(movie: Channel): MovieInfo {
        movieCache[movie.id]?.let { return it }
        val ratingKey = movie.id.removePrefix("plex:")
        val json = try {
            getJson("/library/metadata/$ratingKey")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return super.movieInfo(movie)
        }
        val meta = json.mediaMetadata().firstOrNull() ?: return super.movieInfo(movie)
        meta.longField("viewOffset")?.takeIf { it > 0 }?.let { viewOffsets[ratingKey] = it }
        val info = parsePlexMovieInfo(meta, movie, ::imageUrl)
        movieCache[movie.id] = info
        return info
    }

    override suspend fun seriesSummary(series: Channel): MovieInfo {
        val ratingKey = series.id.removePrefix("plex:")
        val json = try {
            getJson("/library/metadata/$ratingKey")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return super.seriesSummary(series)
        }
        val meta = json.mediaMetadata().firstOrNull() ?: return super.seriesSummary(series)
        val baseInfo = parsePlexMovieInfo(meta, series, ::imageUrl)
        val seasonsCount = meta.intField("childCount")
        val seasonsLabel = when {
            seasonsCount == null || seasonsCount <= 0 -> null
            seasonsCount == 1 -> "1 saison"
            else -> "$seasonsCount saisons"
        }
        return baseInfo.copy(
            meta = listOfNotNull(baseInfo.meta, seasonsLabel).joinToString(" · ").ifBlank { null },
        )
    }

    override suspend fun seriesInfo(series: Channel): SeriesInfo {
        seriesCache[series.id]?.let { return it }
        val ratingKey = series.id.removePrefix("plex:")
        val showJson = try {
            getJson("/library/metadata/$ratingKey")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val leavesJson = getJson("/library/metadata/$ratingKey/allLeaves")
        val showMeta = showJson?.mediaMetadata()?.firstOrNull()
        val showInfo = if (showMeta != null) parsePlexMovieInfo(showMeta, series, ::imageUrl) else null
        val (seasons, offsets) = withContext(Dispatchers.Default) {
            parsePlexEpisodes(leavesJson, series, ::imageUrl)
        }
        viewOffsets.putAll(offsets)
        val result = SeriesInfo(
            name = series.name,
            plot = showInfo?.plot ?: series.plot,
            cover = showInfo?.cover ?: series.logo,
            meta = showInfo?.meta,
            seasons = seasons,
            backdrop = showInfo?.backdrop,
            director = showInfo?.director,
            cast = showInfo?.cast,
            trailer = showInfo?.trailer,
        )
        seriesCache[series.id] = result
        return result
    }

    // ---------- Synchronisation de la reprise avec Plex ----------

    override suspend fun remotePosition(channel: Channel): Long? {
        if (!channel.id.startsWith("plex:")) return null
        val ratingKey = channel.id.removePrefix("plex:")
        val fresh = try {
            val json = getJson("/library/metadata/$ratingKey")
            json.mediaMetadata().firstOrNull()?.longField("viewOffset")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            viewOffsets[ratingKey]
        }
        if (fresh != null && fresh > 0) viewOffsets[ratingKey] = fresh
        return fresh?.takeIf { it > 0 }
    }

    override suspend fun reportProgress(channel: Channel, positionMs: Long, durationMs: Long, state: String) {
        if (!channel.id.startsWith("plex:") || durationMs <= 0) return
        val ratingKey = channel.id.removePrefix("plex:")
        val pos = positionMs.coerceIn(0L, durationMs)
        viewOffsets[ratingKey] = pos
        try {
            http.get("$base/:/timeline") {
                plexHeaders(source.clientId, source.token)
                parameter("ratingKey", ratingKey)
                parameter("key", "/library/metadata/$ratingKey")
                parameter("state", state)
                parameter("time", pos.toString())
                parameter("duration", durationMs.toString())
            }
            val finished = pos > durationMs - 60_000 || pos > durationMs * 0.90
            if (finished && scrobbled.add(ratingKey)) {
                http.get("$base/:/scrobble") {
                    plexHeaders(source.clientId, source.token)
                    parameter("identifier", "com.plexapp.plugins.library")
                    parameter("key", ratingKey)
                }
                viewOffsets.remove(ratingKey)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // La synchro est au mieux : ne jamais perturber la lecture locale
        }
    }
}

// ---------- Helpers de parsing JSON Plex (testables unitairement) ----------

internal data class ParsedPlexItems(
    val channels: List<Channel>,
    val offsets: Map<String, Long>,
)

internal fun JsonObject.mediaContainer(): JsonObject? = this["MediaContainer"] as? JsonObject

internal fun JsonObject.mediaMetadata(): List<JsonObject> =
    (mediaContainer()?.get("Metadata") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

private fun JsonObject.longField(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull ?: s(key)?.toLongOrNull()

private fun JsonObject.intField(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull ?: s(key)?.toIntOrNull()

private fun JsonObject.doubleField(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull ?: s(key)?.toDoubleOrNull()

private fun JsonObject.tagList(key: String, limit: Int = Int.MAX_VALUE): List<String> =
    (this[key] as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.s("tag") }
        ?.take(limit)
        .orEmpty()

private fun JsonObject.firstPartKey(): String? {
    val media = (this["Media"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
    val part = (media["Part"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
    return part.s("key")
}

private fun formatPlexRating(meta: JsonObject): String? {
    val value = meta.doubleField("audienceRating") ?: meta.doubleField("rating") ?: return null
    if (value <= 0.0) return null
    val tenths = (value * 10.0).roundToInt()
    return "${tenths / 10}.${tenths % 10}"
}

internal fun parsePlexSections(json: JsonObject): Map<Section, List<Category>> {
    val dirs = (json.mediaContainer()?.get("Directory") as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        .orEmpty()
    val movies = ArrayList<Category>()
    val series = ArrayList<Category>()
    for (dir in dirs) {
        val key = dir.s("key") ?: continue
        val title = dir.s("title") ?: continue
        when (dir.s("type")?.lowercase()) {
            "movie" -> movies += Category(key, title)
            "show" -> series += Category(key, title)
        }
    }
    return mapOf(
        Section.MOVIES to movies,
        Section.SERIES to series,
    )
}

internal fun parsePlexMediaItems(
    json: JsonObject,
    categoryId: String,
    type: ItemType,
    imageUrl: (String?) -> String?,
): ParsedPlexItems {
    val list = ArrayList<Channel>()
    val offsets = HashMap<String, Long>()
    for (meta in json.mediaMetadata()) {
        val ratingKey = meta.s("ratingKey") ?: continue
        val title = meta.s("title") ?: continue
        val addedMs = meta.longField("addedAt")?.takeIf { it > 0 }?.times(1000L)
        meta.longField("viewOffset")?.takeIf { it > 0 }?.let { offsets[ratingKey] = it }
        val stream = if (type == ItemType.MOVIE) meta.firstPartKey() ?: ratingKey else ratingKey
        list += Channel(
            id = "plex:$ratingKey",
            name = title,
            logo = imageUrl(meta.s("thumb")),
            categoryId = categoryId,
            stream = stream,
            type = type,
            plot = meta.s("summary"),
            rating = formatPlexRating(meta),
            added = addedMs,
        )
    }
    return ParsedPlexItems(list, offsets)
}

internal fun parsePlexMovieInfo(
    meta: JsonObject,
    fallback: Channel,
    imageUrl: (String?) -> String?,
): MovieInfo {
    val year = meta.s("year") ?: meta.s("originallyAvailableAt")
    val genres = meta.tagList("Genre").joinToString(", ").ifBlank { null }
    val durationMin = meta.longField("duration")?.takeIf { it > 0 }?.let { ((it + 30_000L) / 60_000L).toInt() }
    val rating = formatPlexRating(meta)
    val director = meta.tagList("Director", limit = 4).joinToString(", ").ifBlank { null }
    val cast = meta.tagList("Role", limit = 8).joinToString(", ").ifBlank { null }
    return MovieInfo(
        name = meta.s("title") ?: fallback.name,
        plot = meta.s("summary") ?: fallback.plot,
        cover = imageUrl(meta.s("thumb")) ?: fallback.logo,
        backdrop = imageUrl(meta.s("art")),
        meta = movieMetaLine(year, genres, durationMin, rating),
        director = director,
        cast = cast,
    )
}

internal fun parsePlexEpisodes(
    json: JsonObject,
    series: Channel,
    imageUrl: (String?) -> String?,
): Pair<List<Season>, Map<String, Long>> {
    val bySeason = LinkedHashMap<Int, MutableList<Pair<Int, Channel>>>()
    val offsets = HashMap<String, Long>()
    for (meta in json.mediaMetadata()) {
        val ratingKey = meta.s("ratingKey") ?: continue
        val seasonNum = meta.intField("parentIndex") ?: 1
        val epNum = meta.intField("index") ?: 0
        val rawTitle = meta.s("title") ?: "Épisode $epNum"
        val epName = if (epNum > 0) "E${epNum.toString().padStart(2, '0')} · $rawTitle" else rawTitle
        meta.longField("viewOffset")?.takeIf { it > 0 }?.let { offsets[ratingKey] = it }
        val channel = Channel(
            id = "plex:$ratingKey",
            name = epName,
            logo = imageUrl(meta.s("thumb")) ?: series.logo,
            categoryId = series.categoryId,
            stream = meta.firstPartKey() ?: ratingKey,
            number = epNum.takeIf { it > 0 },
            type = ItemType.EPISODE,
            plot = meta.s("summary"),
            parentSeries = series,
        )
        bySeason.getOrPut(seasonNum) { ArrayList() } += epNum to channel
    }
    val seasons = bySeason.entries
        .sortedBy { it.key }
        .map { (num, eps) ->
            Season(
                number = num,
                episodes = eps.sortedBy { it.first }.map { it.second },
            )
        }
    return seasons to offsets
}
