package fr.bonobo.soufflytv.data

import fr.bonobo.soufflytv.model.Category
import fr.bonobo.soufflytv.model.Channel
import fr.bonobo.soufflytv.model.MovieInfo
import fr.bonobo.soufflytv.model.Programme
import fr.bonobo.soufflytv.model.Season
import fr.bonobo.soufflytv.model.Section
import fr.bonobo.soufflytv.model.SeriesInfo
import fr.bonobo.soufflytv.model.Source
import fr.bonobo.soufflytv.model.StreamRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

private const val SEP = "::"

/**
 * Fournisseur virtuel qui réunit plusieurs sources dans une seule interface de visionnage.
 *
 * Les identifiants de catégories et de contenus sont préfixés par « sourceId:: » pour éviter
 * toute collision et router automatiquement lecture, EPG, replay et reprise vers la bonne source.
 */
class MergedProvider(
    private val entries: List<Pair<Source, IptvProvider>>,
) : IptvProvider {

    private val byId: Map<String, IptvProvider> = entries.associate { (src, prov) -> src.id to prov }

    override val sections: List<Section> =
        Section.entries.filter { sec -> entries.any { sec in it.second.sections } }
            .ifEmpty { listOf(Section.LIVE) }

    override val hasLocalEpg: Boolean
        get() = entries.any { it.second.hasLocalEpg }

    private fun tagChannel(sourceId: String, channel: Channel): Channel = channel.copy(
        id = "$sourceId$SEP${channel.id}",
        categoryId = channel.categoryId?.let { "$sourceId$SEP$it" },
        parentSeries = channel.parentSeries?.let { tagChannel(sourceId, it) },
    )

    private fun unwrapChannel(channel: Channel): Channel {
        val origId = channel.id.substringAfter(SEP, channel.id)
        val origCat = channel.categoryId?.let { it.substringAfter(SEP, it) }
        val origParent = channel.parentSeries?.let { unwrapChannel(it) }
        return channel.copy(id = origId, categoryId = origCat, parentSeries = origParent)
    }

    private fun route(channel: Channel): Triple<String, IptvProvider, Channel>? {
        val idx = channel.id.indexOf(SEP)
        if (idx <= 0) return null
        val sourceId = channel.id.substring(0, idx)
        val provider = byId[sourceId] ?: return null
        return Triple(sourceId, provider, unwrapChannel(channel))
    }

    override suspend fun categories(section: Section): List<Category> = coroutineScope {
        val matching = entries.filter { section in it.second.sections }
        val multi = matching.size > 1
        matching.map { (src, prov) ->
            async {
                try {
                    prov.categories(section).map { cat ->
                        Category(
                            id = "${src.id}$SEP${cat.id}",
                            name = cat.name,
                            sourceName = if (multi) src.name else null,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    override suspend fun channels(section: Section, categoryId: String?): List<Channel> {
        if (categoryId != null) {
            val idx = categoryId.indexOf(SEP)
            if (idx <= 0) return emptyList()
            val sourceId = categoryId.substring(0, idx)
            val origCat = categoryId.substring(idx + SEP.length)
            val prov = byId[sourceId] ?: return emptyList()
            return prov.channels(section, origCat).map { tagChannel(sourceId, it) }
        }
        return coroutineScope {
            val matching = entries.filter { section in it.second.sections }
            matching.map { (src, prov) ->
                async {
                    try {
                        prov.channels(section, null).map { tagChannel(src.id, it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
    }

    override suspend fun resolve(channel: Channel): StreamRequest {
        val (_, provider, orig) = route(channel)
            ?: throw IptvException("Source introuvable pour « ${channel.name} »")
        return provider.resolve(orig)
    }

    override suspend fun epg(channel: Channel): List<Programme> {
        val (_, provider, orig) = route(channel) ?: return emptyList()
        return provider.epg(orig)
    }

    override fun epgNow(channel: Channel): Programme? {
        val (_, provider, orig) = route(channel) ?: return null
        return provider.epgNow(orig)
    }

    override suspend fun loadCachedEpg(): Boolean = coroutineScope {
        entries.map { (_, prov) ->
            async {
                try {
                    prov.loadCachedEpg()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
            }
        }.awaitAll().any { it }
    }

    override suspend fun preloadEpg() = coroutineScope {
        entries.map { (_, prov) ->
            async {
                try {
                    prov.preloadEpg()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
            }
        }.awaitAll()
        Unit
    }

    override suspend fun hasReplay(): Boolean = coroutineScope {
        entries.filter { Section.LIVE in it.second.sections }.map { (_, prov) ->
            async {
                try {
                    prov.hasReplay()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
            }
        }.awaitAll().any { it }
    }

    override suspend fun replayProgrammes(channel: Channel): List<Programme> {
        val (_, provider, orig) = route(channel) ?: return emptyList()
        return provider.replayProgrammes(orig)
    }

    override suspend fun resolveReplay(replay: Channel): StreamRequest {
        val (_, provider, orig) = route(replay)
            ?: throw IptvException("Source introuvable pour ce replay")
        return provider.resolveReplay(orig)
    }

    override suspend fun movieInfo(movie: Channel): MovieInfo {
        val (_, provider, orig) = route(movie) ?: return super.movieInfo(movie)
        return provider.movieInfo(orig)
    }

    override suspend fun seriesSummary(series: Channel): MovieInfo {
        val (_, provider, orig) = route(series) ?: return super.seriesSummary(series)
        return provider.seriesSummary(orig)
    }

    override suspend fun seriesInfo(series: Channel): SeriesInfo {
        val (sourceId, provider, orig) = route(series)
            ?: throw IptvException("Source introuvable pour cette série")
        val info = provider.seriesInfo(orig)
        return info.copy(
            seasons = info.seasons.map { season ->
                Season(
                    number = season.number,
                    episodes = season.episodes.map { tagChannel(sourceId, it) },
                )
            },
        )
    }

    override suspend fun remotePosition(channel: Channel): Long? {
        val (_, provider, orig) = route(channel) ?: return null
        return provider.remotePosition(orig)
    }

    override suspend fun reportProgress(channel: Channel, positionMs: Long, durationMs: Long, state: String) {
        val (_, provider, orig) = route(channel) ?: return
        provider.reportProgress(orig, positionMs, durationMs, state)
    }
}
