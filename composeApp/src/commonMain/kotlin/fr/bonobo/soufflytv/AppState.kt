package fr.bonobo.soufflytv

import fr.bonobo.soufflytv.data.ParentalLock
import fr.bonobo.soufflytv.data.ParentalControl
import kotlinx.coroutines.delay
import fr.bonobo.soufflytv.data.ReminderStore
import fr.bonobo.soufflytv.data.Reminder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fr.bonobo.soufflytv.data.AccountBackup
import fr.bonobo.soufflytv.data.AccountBackupCodec
import fr.bonobo.soufflytv.data.EpgCache
import fr.bonobo.soufflytv.data.GoogleDeviceCode
import fr.bonobo.soufflytv.data.GoogleDriveClient
import fr.bonobo.soufflytv.data.GoogleDriveConfig
import fr.bonobo.soufflytv.data.GoogleDriveStore
import fr.bonobo.soufflytv.data.GooglePollResult
import fr.bonobo.soufflytv.data.IptvException
import fr.bonobo.soufflytv.data.IptvProvider
import fr.bonobo.soufflytv.data.LibraryStore
import fr.bonobo.soufflytv.data.MergedProvider
import fr.bonobo.soufflytv.data.PlexPin
import fr.bonobo.soufflytv.data.PlexServerChoice
import fr.bonobo.soufflytv.data.SettingsStore
import fr.bonobo.soufflytv.data.SourceRepository
import fr.bonobo.soufflytv.data.createHttpClient
import fr.bonobo.soufflytv.data.createProvider
import fr.bonobo.soufflytv.data.discoverPlexServers
import fr.bonobo.soufflytv.data.normalizeUrl
import fr.bonobo.soufflytv.data.pollPlexPin
import fr.bonobo.soufflytv.data.requestPlexPin
import fr.bonobo.soufflytv.data.toUserMessage
import fr.bonobo.soufflytv.model.ALL_SOURCES_ID
import fr.bonobo.soufflytv.model.Channel
import fr.bonobo.soufflytv.model.ItemType
import fr.bonobo.soufflytv.model.Season
import fr.bonobo.soufflytv.model.Section
import fr.bonobo.soufflytv.model.Source
import fr.bonobo.soufflytv.platform.deleteAppFile
import fr.bonobo.soufflytv.platform.downloadStreamToFile
import fr.bonobo.soufflytv.platform.nowMillis
import fr.bonobo.soufflytv.platform.readAppFile
import fr.bonobo.soufflytv.platform.writeAppFile
import fr.bonobo.soufflytv.ui.BrowserModel
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** État d'un téléchargement local sur PC (film ou épisode). */
sealed interface DownloadState {
    data class Running(val downloadedBytes: Long, val totalBytes: Long) : DownloadState
    data class Done(val path: String) : DownloadState
    data class Failed(val message: String) : DownloadState
}

/** Restauration : comptes ajoutés / mis à jour, et [full] si favoris, historique et réglages ont suivi. */
data class ImportSummary(val added: Int, val updated: Int, val full: Boolean = false)

sealed interface Screen {
    data object Sources : Screen
    data class AddSource(val editing: Source? = null) : Screen
    data object Settings : Screen
    data class Browse(val source: Source) : Screen
    data class Series(val source: Source, val series: Channel) : Screen
    /** Fiche d'un film ; [channels]/[index] : la liste d'où il vient, transmise au lecteur. */
    data class Movie(val source: Source, val channels: List<Channel>, val index: Int) : Screen
    data class ManageCategories(val source: Source, val section: Section) : Screen
    data class Player(val source: Source, val channels: List<Channel>, val index: Int) : Screen
}

/** État global : navigation, sources, bibliothèque, réglages, connexions ouvertes. */
class AppState {

    private val scope = MainScope()

    /** Ordinateur : boîtes de dialogue dessinées dans la fenêtre (Échap ferme celle du dessus). */
    val dialogs = fr.bonobo.soufflytv.ui.DialogHost()
    private val repository = SourceRepository()
    private val http = createHttpClient()

    val library = LibraryStore(scope)
    val settings = SettingsStore(scope)
    /** Synchronisation Google Drive (appDataFolder) : jetons stockés de façon sécurisée. */
    val googleDrive = GoogleDriveStore(scope)
    private val googleDriveClient = GoogleDriveClient(http)
    /** Rappels posés depuis le guide TV (prévenir N minutes avant, selon les réglages). */
    val reminders = ReminderStore(scope, leadMs = { settings.value.reminderMinutes * 60_000L })
    /** Contrôle parental (code PIN). */
    val parental = ParentalControl(settings)

    /** Rappel dont l'émission commence : bandeau « Ça commence » affiché par-dessus l'écran. */
    var dueReminder by mutableStateOf<Reminder?>(null)
        private set
    val sources: StateFlow<List<Source>> = repository.sources

    var loaded by mutableStateOf(false)
        private set

    var screen: Screen by mutableStateOf<Screen>(Screen.Sources)
        private set

    private val backStack = mutableStateListOf<Screen>()

    val canGoBack: Boolean get() = backStack.isNotEmpty()

    /** Ordinateur : bascule la fenêtre en plein écran. */
    var toggleFullscreen: (() -> Unit)? by mutableStateOf<(() -> Unit)?>(null)
    /** Ordinateur : passer en plein écran (true) ou en revenir (false). */
    var setFullscreen: ((Boolean) -> Unit)? by mutableStateOf<((Boolean) -> Unit)?>(null)
    /** Ordinateur : la fenêtre est en plein écran. */
    var isFullscreen by mutableStateOf(false)

    /** Android : passe en image dans l'image (null si l'appareil ne le permet pas). */
    var enterPictureInPicture: (() -> Unit)? by mutableStateOf<(() -> Unit)?>(null)

    var inPictureInPicture by mutableStateOf(false)

    /** Le lecteur referme d'abord ses panneaux (liste des chaînes, commandes) avant de se fermer. */
    var playerBackHandler: (() -> Boolean)? = null

    /** Où était le focus (télécommande) avant d'ouvrir un écran : clé d'écran → identifiant. */
    val focusMemory = HashMap<String, String>()

    /** Un fournisseur par source, réutilisé tant que la configuration ne change pas. */
    private val providers = HashMap<String, Pair<Source, IptvProvider>>()
    private val browsers = HashMap<String, BrowserModel>()

    init {
        scope.launch {
            settings.load()
            library.load()
            reminders.load()
            repository.load()
            googleDrive.load()
            loaded = true
            if (googleDrive.value.isReady && googleDrive.value.autoSync) {
                launch { runCatching { pullGoogleDrive() } }
            }
            if (settings.value.resumeLastChannel) resumeLastChannel()
            watchReminders()
        }
    }

    /** Toutes les 15 s : un rappel dont l'émission commence (dans la minute) s'affiche. */
    private suspend fun watchReminders() {
        while (true) {
            val now = nowMillis()
            reminders.cleanup(now)
            if (dueReminder == null) {
                val lead = settings.value.reminderMinutes * 60_000L
                dueReminder = reminders.reminders.firstOrNull { now >= it.start - lead && now < it.stop }
            }
            delay(15_000)
        }
    }

    /** « Regarder » : lance la chaîne du rappel (remplace la lecture en cours s'il y en a une). */
    fun watchReminder(reminder: Reminder) {
        reminders.remove(reminder)
        dueReminder = null
        val source = sourceById(reminder.sourceId) ?: return
        val target = Screen.Player(source, listOf(reminder.channel), 0)
        if (screen is Screen.Player) screen = target else navigate(target)
    }

    /** « Ignorer » : le rappel est retiré. */
    fun dismissReminder(reminder: Reminder) {
        reminders.remove(reminder)
        dueReminder = null
    }

    /** Démarrage façon TiviMate : on rouvre la source et on relance la dernière chaîne en direct. */
    private fun resumeLastChannel() {
        val entry = library.recents.firstOrNull { it.channel.type == ItemType.LIVE } ?: return
        val source = sourceById(entry.sourceId) ?: return
        val playlist = library.recents
            .filter { it.sourceId == source.id && it.channel.type == ItemType.LIVE }
            .map { it.channel }
        navigate(Screen.Browse(source))
        navigate(Screen.Player(source, playlist, playlist.indexOf(entry.channel).coerceAtLeast(0)))
    }

    // ---------- Navigation ----------

    /** Ouvre un écran ; réglages et comptes demandent le code PIN si le contrôle parental les protège. */
    fun navigate(target: Screen) {
        when (target) {
            Screen.Settings -> parental.guard(ParentalLock.SETTINGS, "Ouvrir les réglages") { go(target) }
            is Screen.ManageCategories -> parental.guard(ParentalLock.SETTINGS, "Modifier les filtres") { go(target) }
            is Screen.AddSource -> parental.guard(ParentalLock.ACCOUNTS, "Ajouter ou modifier un compte") { go(target) }
            else -> go(target)
        }
    }

    private fun go(target: Screen) {
        backStack += screen
        screen = target
    }

    /**
     * Après un changement du guide TV (décalage, mise à jour) : les fournisseurs sont recréés,
     * le guide est relu (avec les nouvelles heures) au prochain affichage.
     */
    fun reloadGuides(clearCache: Boolean) {
        val ids = providers.keys.toList()
        providers.clear()
        browsers.clear()
        if (clearCache) scope.launch { ids.forEach { EpgCache.delete(it) } }
    }

    /** @return false s'il n'y a plus rien en arrière (l'application peut se fermer). */
    fun back(): Boolean {
        val current = screen
        if (current is Screen.Player && playerBackHandler?.invoke() == true) return true
        if (current is Screen.Browse && browsers[current.source.id]?.consumeBack() == true) return true
        if (backStack.isEmpty()) return false
        screen = backStack.removeAt(backStack.lastIndex)
        return true
    }

    /** Retour direct à l'accueil (liste des sources). */
    fun home() {
        backStack.clear()
        screen = Screen.Sources
    }

    fun open(source: Source) = navigate(Screen.Browse(source))

    /** Ouvre un élément : une série affiche ses saisons, le reste part en lecture. */
    fun openItem(source: Source, list: List<Channel>, index: Int) {
        val item = list[index]
        if (item.type == ItemType.SERIES) {
            navigate(Screen.Series(source, item))
        } else if (item.type == ItemType.MOVIE) {
            val playable = list.filter { it.type != ItemType.SERIES }
            navigate(Screen.Movie(source, playable, playable.indexOf(item).coerceAtLeast(0)))
        } else {
            val playable = list.filter { it.type != ItemType.SERIES }
            navigate(Screen.Player(source, playable, playable.indexOf(item).coerceAtLeast(0)))
        }
    }

    fun play(source: Source, channels: List<Channel>, index: Int) =
        navigate(Screen.Player(source, channels, index))

    fun mergedSource(): Source.Merged = Source.Merged(count = sources.value.size)

    fun openAllSources() = open(mergedSource())

    fun sourceById(id: String): Source? =
        if (id == ALL_SOURCES_ID && sources.value.size >= 2) mergedSource()
        else sources.value.firstOrNull { it.id == id }

    // ---------- Sources ----------

    private var mergedSnapshot: List<Source> = emptyList()

    fun provider(source: Source): IptvProvider {
        if (source is Source.Merged) {
            val current = sources.value
            providers[ALL_SOURCES_ID]?.let { (_, provider) ->
                if (mergedSnapshot == current) return provider
            }
            val merged = MergedProvider(current.map { it to provider(it) })
            mergedSnapshot = current
            providers[ALL_SOURCES_ID] = source to merged
            browsers.remove(ALL_SOURCES_ID)
            return merged
        }
        providers[source.id]?.let { (cached, provider) -> if (cached == source) return provider }
        val provider = createProvider(source, http)
        providers[source.id] = source to provider
        browsers.remove(source.id)
        providers.remove(ALL_SOURCES_ID)
        browsers.remove(ALL_SOURCES_ID)
        return provider
    }

    fun browser(source: Source): BrowserModel {
        val provider = provider(source)
        return browsers.getOrPut(source.id) { BrowserModel(provider, scope, source.id, library, settings, parental) }
    }

    /** Teste une source avant enregistrement ; garde la connexion pour éviter un second téléchargement. */
    suspend fun testSource(source: Source): String {
        val provider = provider(source)
        return when (source) {
            is Source.M3u -> {
                val section = provider.sections.first()
                val categories = provider.categories(section)
                "Connexion réussie · ${provider.channels(section, null).size} chaînes, ${categories.size} catégories"
            }
            is Source.Plex -> {
                val movies = provider.categories(Section.MOVIES).size
                val series = provider.categories(Section.SERIES).size
                "Connexion réussie · ${movies + series} bibliothèque(s) ($movies films, $series séries)"
            }
            else -> {
                val section = provider.sections.first()
                val categories = provider.categories(section)
                "Connexion réussie · ${categories.size} catégories"
            }
        }
    }

    // ---------- Connexion Plex (code PIN + découverte) ----------

    suspend fun requestPlexPin(clientId: String): PlexPin = requestPlexPin(http, clientId)

    suspend fun pollPlexPin(pin: PlexPin): String? = pollPlexPin(http, pin)

    suspend fun discoverPlexServers(token: String, clientId: String): List<PlexServerChoice> =
        discoverPlexServers(http, token, clientId)

    /** Envoie l'avancement de lecture au serveur (ex. Plex timeline/scrobble) sans bloquer l'interface. */
    fun reportPlaybackProgress(source: Source, channel: Channel, positionMs: Long, durationMs: Long, playbackState: String) {
        if (durationMs <= 0) return
        val provider = provider(source)
        scope.launch { provider.reportProgress(channel, positionMs, durationMs, playbackState) }
    }

    // ---------- Téléchargements locaux (PC / Windows) ----------

    /** Clé « sourceId|channelId » → état du téléchargement. */
    val downloads = mutableStateMapOf<String, DownloadState>()
    private val downloadJobs = HashMap<String, Job>()

    fun downloadKey(sourceId: String, channelId: String): String = "$sourceId|$channelId"

    fun startDownload(source: Source, channel: Channel, subFolder: String, baseName: String = channel.name) {
        val key = downloadKey(source.id, channel.id)
        if (downloadJobs[key]?.isActive == true) return
        downloads[key] = DownloadState.Running(0L, -1L)
        downloadJobs[key] = scope.launch {
            try {
                val req = provider(source).resolve(channel)
                val path = downloadStreamToFile(req.url, req.headers, subFolder, baseName) { dl, total ->
                    scope.launch { downloads[key] = DownloadState.Running(dl, total) }
                }
                downloads[key] = DownloadState.Done(path)
            } catch (e: CancellationException) {
                downloads.remove(key)
                throw e
            } catch (e: Throwable) {
                downloads[key] = DownloadState.Failed(e.toUserMessage())
            } finally {
                downloadJobs.remove(key)
            }
        }
    }

    fun cancelDownload(sourceId: String, channelId: String) {
        val key = downloadKey(sourceId, channelId)
        downloadJobs.remove(key)?.cancel()
        downloads.remove(key)
    }

    /** Télécharge tous les épisodes d'une saison les uns après les autres. */
    fun downloadSeason(source: Source, seriesName: String, season: Season) {
        val seasonFolder = "Séries/$seriesName/Saison ${season.number.toString().padStart(2, '0')}"
        scope.launch {
            for (episode in season.episodes) {
                val key = downloadKey(source.id, episode.id)
                if (downloads[key] is DownloadState.Done || downloadJobs[key]?.isActive == true) continue
                startDownload(source, episode, seasonFolder, episode.name)
                downloadJobs[key]?.join()
            }
        }
    }

    /** Résout l'URL directe d'un film ou d'un épisode (pour la copier dans le presse-papiers). */
    suspend fun resolveStreamUrl(source: Source, channel: Channel): String =
        provider(source).resolve(channel).url

    /** Résout toutes les URLs d'une saison (une par ligne). */
    suspend fun resolveSeasonUrls(source: Source, season: Season): List<String> {
        val prov = provider(source)
        return season.episodes.mapNotNull { ep ->
            try {
                prov.resolve(ep).url
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun saveSource(source: Source) {
        providers.remove(ALL_SOURCES_ID)
        browsers.remove(ALL_SOURCES_ID)
        scope.launch {
            repository.save(source)
            if (googleDrive.value.isReady && googleDrive.value.autoSync) {
                runCatching { pushGoogleDrive() }
            }
        }
        back()
    }

    fun deleteSource(source: Source) {
        providers.remove(source.id)
        browsers.remove(source.id)
        providers.remove(ALL_SOURCES_ID)
        browsers.remove(ALL_SOURCES_ID)
        library.removeSource(source.id)
        scope.launch {
            repository.remove(source.id)
            EpgCache.delete(source.id)
            if (source is Source.M3u && source.localFile != null) deleteAppFile(source.localFile)
            if (googleDrive.value.isReady && googleDrive.value.autoSync) {
                runCatching { pushGoogleDrive() }
            }
        }
    }

    // ---------- Synchronisation Google Drive ----------

    suspend fun requestGoogleDeviceCode(clientId: String): GoogleDeviceCode =
        googleDriveClient.requestDeviceCode(clientId)

    suspend fun pollGoogleDeviceCode(clientId: String, clientSecret: String, deviceCode: String): GooglePollResult =
        googleDriveClient.pollDeviceCode(clientId, clientSecret, deviceCode)

    suspend fun pushGoogleDrive(config: GoogleDriveConfig = googleDrive.value, full: Boolean = true): String {
        if (!config.isReady) throw IptvException("Connecte Google Drive et choisis un mot de passe de chiffrement")
        val encrypted = exportAccounts(config.syncPassword, full = full)
        val updated = googleDriveClient.push(config, encrypted)
        googleDrive.save(updated)
        val n = sources.value.size
        return "Sauvegarde envoyée sur Google Drive ($n source${if (n > 1) "s" else ""})"
    }

    suspend fun pullGoogleDrive(config: GoogleDriveConfig = googleDrive.value): ImportSummary {
        if (!config.isReady) throw IptvException("Connecte Google Drive et choisis un mot de passe de chiffrement")
        val (updated, text) = googleDriveClient.pull(config)
        if (text == null) {
            googleDrive.save(updated)
            throw IptvException("Aucune sauvegarde SoufflyTV trouvée sur ton Google Drive")
        }
        val summary = importAccounts(text, config.syncPassword)
        providers.remove(ALL_SOURCES_ID)
        browsers.remove(ALL_SOURCES_ID)
        googleDrive.save(updated)
        return summary
    }

    // ---------- Sauvegarde des comptes ----------

    /** Fichier chiffré contenant toutes les sources (et les playlists importées depuis un fichier). */
    suspend fun exportAccounts(password: String, full: Boolean = false): String {
        val list = sources.value
        val playlists = list.filterIsInstance<Source.M3u>()
            .mapNotNull { m3u -> m3u.localFile?.let { file -> readAppFile(file)?.let { file to it } } }
            .toMap()
        // Sauvegarde complète : favoris, historique, filtres, rappels et réglages (sans le code parental)
        val backup = AccountBackup(
            exportedAt = nowMillis(),
            sources = list,
            playlists = playlists,
            library = if (full) library.snapshot() else null,
            settings = if (full) settings.value.copy(parental = false, pinHash = "") else null,
            reminders = if (full) reminders.reminders else emptyList(),
        )
        return withContext(Dispatchers.Default) { AccountBackupCodec.encode(backup, password) }
    }

    /**
     * Restaure une sauvegarde : les comptes absents sont ajoutés, ceux déjà présents (même compte) sont mis à jour.
     * Lève [fr.bonobo.soufflytv.data.BackupException] si le fichier ou le mot de passe ne conviennent pas.
     */
    suspend fun importAccounts(text: String, password: String): ImportSummary {
        val backup = withContext(Dispatchers.Default) { AccountBackupCodec.decode(text, password) }
        backup.playlists.forEach { (file, content) -> writeAppFile(file, content) }
        val existing = sources.value.map { it.id }.toSet()
        val updated = backup.sources.count { it.id in existing }
        repository.saveAll(backup.sources)
        // Sauvegarde complète : on ajoute favoris, historique, rappels… et on reprend les réglages,
        // sauf ceux propres à cet appareil (taille du texte, AFR, DNS, plein écran…) et le contrôle parental
        backup.library?.let { library.merge(it) }
        reminders.merge(backup.reminders, nowMillis())
        backup.settings?.let { saved ->
            settings.update { current ->
                saved.copy(
                    parental = current.parental,
                    pinHash = current.pinHash,
                    lockAdult = current.lockAdult,
                    lockSettings = current.lockSettings,
                    lockAccounts = current.lockAccounts,
                    textSize = current.textSize,
                    autoFrameRate = current.autoFrameRate,
                    autoLandscape = current.autoLandscape,
                    autoPip = current.autoPip,
                    autoFullscreen = current.autoFullscreen,
                    dns = current.dns,
                )
            }
        }
        val full = backup.library != null || backup.settings != null
        return ImportSummary(added = backup.sources.size - updated, updated = updated, full = full)
    }

    /** Sauvegarde déposée en ligne (pratique pour une TV sans explorateur de fichiers). */
    suspend fun downloadText(url: String): String {
        val response = http.get(normalizeUrl(url))
        if (!response.status.isSuccess()) error("Le serveur répond ${response.status.value}")
        return response.bodyAsText()
    }

    fun close() {
        scope.cancel()
        http.close()
    }
}
