package fr.bonobo.soufflytv

import fr.bonobo.soufflytv.data.HOUR_MS
import fr.bonobo.soufflytv.data.categoryGroup
import fr.bonobo.soufflytv.data.groupCategories
import fr.bonobo.soufflytv.model.Category
import fr.bonobo.soufflytv.data.M3uParser
import fr.bonobo.soufflytv.data.XmltvParser
import fr.bonobo.soufflytv.data.decodeBase64OrRaw
import fr.bonobo.soufflytv.data.epgBaseName
import fr.bonobo.soufflytv.data.extractStreamUrl
import fr.bonobo.soufflytv.data.formatDuration
import fr.bonobo.soufflytv.data.isAdultCategory
import fr.bonobo.soufflytv.data.isValidMac
import fr.bonobo.soufflytv.data.normalizeChannelName
import fr.bonobo.soufflytv.data.normalizeMac
import fr.bonobo.soufflytv.data.parseXmltvTime
import fr.bonobo.soufflytv.data.parseXtreamUrl
import fr.bonobo.soufflytv.data.stalkerEndpoints
import fr.bonobo.soufflytv.model.ItemType
import fr.bonobo.soufflytv.model.Source
import fr.bonobo.soufflytv.data.AccountBackup
import fr.bonobo.soufflytv.data.AccountBackupCodec
import fr.bonobo.soufflytv.data.BackupException
import fr.bonobo.soufflytv.data.backupFileName
import fr.bonobo.soufflytv.data.civilFromDays
import fr.bonobo.soufflytv.data.movieMetaLine
import fr.bonobo.soufflytv.data.parseRuntimeMinutes
import fr.bonobo.soufflytv.data.ratingValue
import fr.bonobo.soufflytv.data.trailerUrl
import fr.bonobo.soufflytv.data.runtimeLabel
import fr.bonobo.soufflytv.data.LenientJson
import fr.bonobo.soufflytv.data.buildDriveMultipartBody
import fr.bonobo.soufflytv.data.parseDriveFirstFileId
import fr.bonobo.soufflytv.data.parsePlexEpisodes
import fr.bonobo.soufflytv.data.parsePlexMediaItems
import fr.bonobo.soufflytv.data.parsePlexMovieInfo
import fr.bonobo.soufflytv.data.parsePlexResources
import fr.bonobo.soufflytv.data.parsePlexSections
import fr.bonobo.soufflytv.model.Channel
import fr.bonobo.soufflytv.model.Section
import fr.bonobo.soufflytv.player.TrackOption
import kotlinx.serialization.json.JsonObject
import fr.bonobo.soufflytv.player.isAudioDescription
import fr.bonobo.soufflytv.player.pickAudioTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParsersTest {

    @Test
    fun m3uExtended() {
        val text = """
            #EXTM3U url-tvg="http://g/a.xml.gz, http://g/b.xml"
            #EXTINF:-1 tvg-id="a" tvg-chno="5" tvg-logo="http://logo/a.png" group-title="Infos, Monde",Chaîne A, HD
            #EXTVLCOPT:http-user-agent=TestUA
            http://serveur/a.ts
            #EXTINF:-1,Chaîne B
            #EXTGRP:Sport
            http://serveur/b.m3u8
            http://serveur/movie/u/p/sans-titre.mkv
        """.trimIndent()

        val playlist = M3uParser.parse(text)
        val list = playlist.channels
        assertEquals(listOf("http://g/a.xml.gz", "http://g/b.xml"), playlist.epgUrls)
        assertEquals(3, list.size)

        val a = list[0]
        assertEquals("Chaîne A, HD", a.name)
        assertEquals("Infos, Monde", a.categoryId)
        assertEquals("http://logo/a.png", a.logo)
        assertEquals(5, a.number)
        assertEquals("a", a.epgId)
        assertEquals("TestUA", a.headers["User-Agent"])
        assertEquals(ItemType.LIVE, a.type)

        assertEquals("Sport", list[1].categoryId)
        assertTrue(list[1].headers.isEmpty())

        assertEquals("sans-titre.mkv", list[2].name)
        assertEquals(M3uParser.NO_GROUP, list[2].categoryId)
        assertEquals(ItemType.MOVIE, list[2].type)

        // identifiant stable : les favoris survivent à un rechargement
        assertEquals(a.id, M3uParser.parse(text).channels[0].id)
    }

    @Test
    fun xmltvTimes() {
        assertEquals(0L, parseXmltvTime("19700101000000 +0000"))
        assertEquals(1_763_495_100_000L, parseXmltvTime("20251118204500 +0100"))
        assertEquals(parseXmltvTime("20240301043000 +0000"), parseXmltvTime("20240229233000 -0500"))
        assertNull(parseXmltvTime("2026"))
    }

    @Test
    fun xmltvStreaming() {
        val xml = """<tv>
          <channel id="TF1.fr"><display-name>TF1</display-name></channel>
          <channel id="m6.fr"><display-name>M6 HD</display-name></channel>
          <programme start="20261118200000 +0100" stop="20261118204500 +0100" channel="TF1.fr"><title>Le 20h &amp; météo</title><desc>Infos</desc></programme>
          <programme start="20261118210000 +0100" stop="20261118220000 +0100" channel="m6.fr"><title>Caf&#233;</title></programme>
          <programme start="20261118210000 +0100" stop="20261118220000 +0100" channel="autre"><title>Ignoré</title></programme>
        </tv>"""
        val from = parseXmltvTime("20261118000000 +0100")!!
        val parser = XmltvParser(setOf("tf1.fr"), setOf(normalizeChannelName("M6")), from, from + 48 * HOUR_MS)
        xml.chunked(23).forEach { parser.feed(it) } // découpage arbitraire, comme sur le réseau
        val result = parser.finish()
        assertEquals("Le 20h & météo", result["tf1.fr"]?.single()?.title)
        assertEquals("Infos", result["tf1.fr"]?.single()?.description)
        assertEquals("m6.fr", parser.idForName(normalizeChannelName("M6")))
        assertEquals("Café", result["m6.fr"]?.single()?.title)
        assertNull(result["autre"])
    }

    @Test
    fun macAddress() {
        assertEquals("00:1A:79:AB:CD:EF", normalizeMac("001a79abcdef"))
        assertEquals("00:1A:79:AB:CD:EF", normalizeMac("00-1a-79-ab-cd-ef"))
        assertTrue(isValidMac("00:1A:79:AB:CD:EF"))
        assertFalse(isValidMac("00:1A:79:AB:CD"))
        assertFalse(isValidMac("00:1A:79:AB:CD:XZ"))
    }

    @Test
    fun stalkerEndpointGuessing() {
        assertEquals(
            listOf(
                "http://p.example:8080/server/load.php",
                "http://p.example:8080/portal.php",
                "http://p.example:8080/stalker_portal/server/load.php",
            ),
            stalkerEndpoints("p.example:8080/c/"),
        )
        assertEquals(
            "http://p.example/stalker_portal/server/load.php",
            stalkerEndpoints("http://p.example/stalker_portal/c/").first(),
        )
        assertEquals(listOf("http://p.example/portal.php"), stalkerEndpoints("http://p.example/portal.php"))
    }

    @Test
    fun stalkerCommand() {
        assertEquals("http://h/live/1.ts", extractStreamUrl("ffmpeg http://h/live/1.ts"))
        assertEquals("http://h/x", extractStreamUrl("http://h/x"))
        assertNull(extractStreamUrl("ffmpeg"))
    }

    @Test
    fun xtreamHelpers() {
        val parsed = parseXtreamUrl("http://x.example:8080/get.php?username=bob&password=secret&type=m3u_plus")
        assertEquals(Triple("http://x.example:8080", "bob", "secret"), parsed)
        assertNull(parseXtreamUrl("http://x.example:8080"))
        assertEquals("Le 20h de TF1", decodeBase64OrRaw("TGUgMjBoIGRlIFRGMQ=="))
        assertEquals("Journal de 20h", decodeBase64OrRaw("Journal de 20h"))
    }

    @Test
    fun misc() {
        assertTrue(isAdultCategory("XXX | Adult"))
        assertTrue(isAdultCategory("FR: Adultes +18"))
        assertFalse(isAdultCategory("Sport"))
        assertEquals("1:02:03", formatDuration(3_723_000))
        assertEquals("1:05", formatDuration(65_000))
        assertEquals("tf1", normalizeChannelName("TF1 HD"))
    }

    @Test
    fun countryGroups() {
        assertEquals("FR", categoryGroup("FR: Sport"))
        assertEquals("FR", categoryGroup("|FR| TF1 HD"))
        assertEquals("UK", categoryGroup("[UK] News"))
        assertEquals("AR", categoryGroup("AR-Sports"))
        assertEquals("DE", categoryGroup("DE Kino"))
        assertNull(categoryGroup("Documentaires"))
        assertNull(categoryGroup("TF1"))
        val groups = groupCategories(listOf("FR: A", "FR: B", "UK: A", "UK: B", "UK: C", "DE: seul").mapIndexed { i, n -> Category("$i", n) })
        assertEquals(listOf("UK", "FR"), groups.map { it.name })
    }

    @Test
    fun channelVariants() {
        assertEquals("tf1", epgBaseName("|FR| TF1 SD"))
        assertEquals("tf1", epgBaseName("|FR| TF1 4K HDR UHD (Résolution Exclus)"))
        assertEquals("france2", epgBaseName("|FR| FRANCE 2 SD"))
        assertEquals("tf1seriesfilms", epgBaseName("|FR| TF1 SERIES FILMS HD"))
        assertEquals("canalsport", epgBaseName("|FR| CANAL+ SPORT FHD"))
    }

    @Test
    fun audioDescription() {
        assertTrue(isAudioDescription("Audiodescription", null))
        assertTrue(isAudioDescription("Français (AD)", "fra"))
        assertTrue(isAudioDescription(null, "qad"))
        assertTrue(isAudioDescription("Piste 2 - [qad]", null))
        assertFalse(isAudioDescription("Français", "fra"))
        assertFalse(isAudioDescription("Adventure", null))

        val tracks = listOf(
            TrackOption("0", "Français", selected = false, language = "fra"),
            TrackOption("1", "Français AD", selected = true, language = "fra", audioDescription = true),
            TrackOption("2", "Anglais", selected = false, language = "eng"),
        )
        assertEquals("0", pickAudioTrack(tracks, wantAudioDescription = false)?.id)
        assertEquals(null, pickAudioTrack(tracks, wantAudioDescription = true))
    }

    @Test
    fun accountBackup() {
        assertEquals("SoufflyTV-comptes-1970-01-01.json", backupFileName(0))
        assertEquals(Triple(2024, 2, 29), civilFromDays(19_782))

        val sources = listOf(
            Source.Xtream("x1", "Mon Xtream", "http://exemple.com:8080", "franck", "motdepasse"),
            Source.M3u("m1", "Playlist", "http://exemple.com/liste.m3u", null, null),
            Source.Plex("p1", "Mon Plex", "http://192.168.1.10:32400", "tok_secret_123", "soufflytv-p1"),
        )
        val text = AccountBackupCodec.encode(AccountBackup(1L, sources, mapOf("p.m3u" to "#EXTM3U")), "secret123")
        assertFalse("motdepasse" in text) // identifiants illisibles sans le mot de passe
        val restored = AccountBackupCodec.decode(text, "secret123")
        assertEquals(sources, restored.sources)
        assertEquals("#EXTM3U", restored.playlists["p.m3u"])
        assertFailsWith<BackupException> { AccountBackupCodec.decode(text, "mauvais") }
        assertFailsWith<BackupException> { AccountBackupCodec.decode("pas une sauvegarde", "secret123") }
    }

    @Test
    fun movieDetails() {
        assertEquals("1 h 57", runtimeLabel(117))
        assertEquals("45 min", runtimeLabel(45))
        assertEquals(117, parseRuntimeMinutes("01:57:10"))
        assertEquals(null, parseRuntimeMinutes("N/A"))
        assertEquals("2014 · Action · 1 h 57 · ★ 6,1", movieMetaLine("2014-02-12", "Action", 117, "6.1"))
        assertEquals(null, movieMetaLine(null, "", null, "0"))
        assertEquals("6,9", ratingValue("6.9"))
        assertEquals("10,0", ratingValue("10"))
        assertEquals(null, ratingValue("N/A"))
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", trailerUrl("dQw4w9WgXcQ"))
        assertEquals("https://youtu.be/abc", trailerUrl(" https://youtu.be/abc "))
        assertEquals(null, trailerUrl(""))
        assertEquals(null, trailerUrl("pas une vidéo"))
    }

    @Test
    fun plexParsing() {
        val resourcesJson = """[
          {
            "name": "Mon NAS",
            "provides": "server",
            "accessToken": "srv-tok",
            "connections": [
              {"uri": "https://relay.plex.direct:8443", "local": false, "relay": true},
              {"uri": "https://public.plex.direct:32400", "local": false, "relay": false},
              {"uri": "http://192.168.1.20:32400", "local": true, "relay": false}
            ]
          },
          {
            "name": "Mon Téléphone",
            "provides": "client",
            "connections": [{"uri": "http://192.168.1.50:32500", "local": true, "relay": false}]
          }
        ]"""
        val servers = parsePlexResources(resourcesJson, "fallback")
        assertEquals(3, servers.size)
        // Local direct en premier, puis distant, puis relais
        assertEquals("http://192.168.1.20:32400", servers[0].uri)
        assertTrue(servers[0].local && !servers[0].relay)
        assertEquals("https://public.plex.direct:32400", servers[1].uri)
        assertEquals("https://relay.plex.direct:8443", servers[2].uri)
        assertTrue(servers[2].relay)

        val sectionsJson = LenientJson.parseToJsonElement(
            """{"MediaContainer":{"Directory":[
              {"key":"1","type":"movie","title":"Films"},
              {"key":"2","type":"show","title":"Séries"},
              {"key":"3","type":"artist","title":"Musique"}
            ]}}"""
        ) as JsonObject
        val sections = parsePlexSections(sectionsJson)
        assertEquals(1, sections[Section.MOVIES]?.size)
        assertEquals("Films", sections[Section.MOVIES]?.first()?.name)
        assertEquals(1, sections[Section.SERIES]?.size)
        assertEquals("Séries", sections[Section.SERIES]?.first()?.name)

        val moviesJson = LenientJson.parseToJsonElement(
            """{"MediaContainer":{"Metadata":[
              {
                "ratingKey":"42",
                "title":"Inception",
                "thumb":"/library/metadata/42/thumb/1",
                "art":"/library/metadata/42/art/1",
                "summary":"Un voleur dans les rêves.",
                "audienceRating":8.8,
                "year":2010,
                "duration":8880000,
                "addedAt":1700000000,
                "viewOffset":120000,
                "Genre":[{"tag":"Science-fiction"},{"tag":"Action"}],
                "Director":[{"tag":"Christopher Nolan"}],
                "Role":[{"tag":"Leonardo DiCaprio"},{"tag":"Elliot Page"}],
                "Media":[{"Part":[{"key":"/library/parts/99/1/inception.mkv"}]}]
              }
            ]}}"""
        ) as JsonObject
        val parsedMovies = parsePlexMediaItems(moviesJson, "1", ItemType.MOVIE) { it?.let { p -> "http://plex$p" } }
        assertEquals(1, parsedMovies.channels.size)
        val m = parsedMovies.channels.first()
        assertEquals("plex:42", m.id)
        assertEquals("Inception", m.name)
        assertEquals("/library/parts/99/1/inception.mkv", m.stream)
        assertEquals("8.8", m.rating)
        assertEquals(1_700_000_000_000L, m.added)
        assertEquals(120_000L, parsedMovies.offsets["42"])

        val metaObj = (moviesJson["MediaContainer"] as JsonObject)["Metadata"]!!.let {
            (it as kotlinx.serialization.json.JsonArray).first() as JsonObject
        }
        val info = parsePlexMovieInfo(metaObj, m) { it?.let { p -> "http://plex$p" } }
        assertEquals("Christopher Nolan", info.director)
        assertEquals("Leonardo DiCaprio, Elliot Page", info.cast)
        assertEquals("http://plex/library/metadata/42/art/1", info.backdrop)
        assertTrue(info.meta!!.contains("2010"))
        assertTrue(info.meta!!.contains("Science-fiction"))

        val series = Channel(id = "plex:100", name = "Dark", stream = "100", type = ItemType.SERIES, categoryId = "2")
        val leavesJson = LenientJson.parseToJsonElement(
            """{"MediaContainer":{"Metadata":[
              {"ratingKey":"102","parentIndex":2,"index":1,"title":"Débuts","Media":[{"Part":[{"key":"/library/parts/201/ep.mkv"}]}]},
              {"ratingKey":"101","parentIndex":1,"index":2,"title":"Mensonges","Media":[{"Part":[{"key":"/library/parts/102/ep.mkv"}]}]},
              {"ratingKey":"100","parentIndex":1,"index":1,"title":"Secrets","viewOffset":45000,"Media":[{"Part":[{"key":"/library/parts/101/ep.mkv"}]}]}
            ]}}"""
        ) as JsonObject
        val (seasons, epOffsets) = parsePlexEpisodes(leavesJson, series) { it }
        assertEquals(2, seasons.size)
        assertEquals(1, seasons[0].number)
        assertEquals(listOf("E01 · Secrets", "E02 · Mensonges"), seasons[0].episodes.map { it.name })
        assertEquals(2, seasons[1].number)
        assertEquals(listOf("E01 · Débuts"), seasons[1].episodes.map { it.name })
        assertEquals(45_000L, epOffsets["100"])
    }

    @Test
    fun googleDriveHelpers() {
        val body = buildDriveMultipartBody("bnd123", "soufflytv-sync.json", """{"ok":true}""")
        assertTrue(body.contains("--bnd123"))
        assertTrue(body.contains(""""name":"soufflytv-sync.json""""))
        assertTrue(body.contains("""{"ok":true}"""))
        assertTrue(body.endsWith("--bnd123--"))

        assertEquals("file_abc", parseDriveFirstFileId("""{"files":[{"id":"file_abc","modifiedTime":"2026-01-01"}]}"""))
        assertNull(parseDriveFirstFileId("""{"files":[]}"""))
    }
}
