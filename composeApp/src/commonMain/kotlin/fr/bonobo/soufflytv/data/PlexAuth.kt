package fr.bonobo.soufflytv.data

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** Code PIN temporaire obtenu sur plex.tv pour lier un compte (https://plex.tv/link). */
data class PlexPin(
    val id: Long,
    val code: String,
    val clientId: String,
)

/** Un serveur Plex (et une de ses adresses de connexion) découvert via plex.tv. */
data class PlexServerChoice(
    val name: String,
    val uri: String,
    val local: Boolean,
    val relay: Boolean,
    val accessToken: String,
)

internal fun HttpRequestBuilder.plexHeaders(clientId: String, token: String? = null) {
    header("Accept", "application/json")
    header("X-Plex-Product", "SoufflyTV")
    header("X-Plex-Version", "0.9.14")
    header("X-Plex-Platform", "SoufflyTV")
    header("X-Plex-Device", "SoufflyTV")
    header("X-Plex-Client-Identifier", clientId.ifBlank { "soufflytv" })
    if (!token.isNullOrBlank()) header("X-Plex-Token", token)
}

/** Demande un code à 4 caractères à saisir sur https://plex.tv/link. */
suspend fun requestPlexPin(http: HttpClient, clientId: String): PlexPin {
    val response = http.post("https://plex.tv/api/v2/pins") {
        plexHeaders(clientId)
        parameter("strong", "false")
    }
    if (!response.status.isSuccess()) {
        throw IptvException("Impossible d'obtenir un code Plex (${response.status.value})")
    }
    val obj = LenientJson.parseToJsonElement(response.bodyAsText()) as? JsonObject
        ?: throw IptvException("Réponse Plex inattendue")
    val id = (obj["id"] as? JsonPrimitive)?.longOrNull
        ?: obj.s("id")?.toLongOrNull()
        ?: throw IptvException("Identifiant PIN manquant")
    val code = obj.s("code") ?: throw IptvException("Code PIN manquant")
    return PlexPin(id = id, code = code, clientId = clientId)
}

/** Vérifie si l'utilisateur a validé le code sur plex.tv/link ; retourne le token si oui, sinon null. */
suspend fun pollPlexPin(http: HttpClient, pin: PlexPin): String? {
    val response = http.get("https://plex.tv/api/v2/pins/${pin.id}") {
        plexHeaders(pin.clientId)
    }
    if (!response.status.isSuccess()) return null
    val obj = LenientJson.parseToJsonElement(response.bodyAsText()) as? JsonObject ?: return null
    return obj.s("authToken")
}

/** Liste les serveurs Plex accessibles par ce compte (local, distant, relais). */
suspend fun discoverPlexServers(http: HttpClient, token: String, clientId: String): List<PlexServerChoice> {
    val response = http.get("https://plex.tv/api/v2/resources") {
        plexHeaders(clientId, token)
        parameter("includeHttps", "1")
        parameter("includeRelay", "1")
    }
    if (!response.status.isSuccess()) {
        throw IptvException("Impossible de lister les serveurs Plex (${response.status.value})")
    }
    return parsePlexResources(response.bodyAsText(), fallbackToken = token)
}

/** Parse la réponse JSON de /api/v2/resources en choix de serveurs triés (local d'abord, relais en dernier). */
internal fun parsePlexResources(jsonText: String, fallbackToken: String): List<PlexServerChoice> {
    val array = LenientJson.parseToJsonElement(jsonText) as? JsonArray ?: return emptyList()
    val result = ArrayList<PlexServerChoice>()
    for (element in array) {
        val obj = element as? JsonObject ?: continue
        val provides = obj.s("provides").orEmpty()
        if (!provides.split(',').any { it.trim().equals("server", ignoreCase = true) }) continue
        val name = obj.s("name") ?: "Serveur Plex"
        val accessToken = obj.s("accessToken") ?: fallbackToken
        val connections = obj["connections"] as? JsonArray ?: continue
        val seenUris = HashSet<String>()
        for (connEl in connections) {
            val conn = connEl as? JsonObject ?: continue
            val uri = conn.s("uri")?.trimEnd('/') ?: continue
            if (!seenUris.add(uri)) continue
            val local = (conn["local"] as? JsonPrimitive)?.booleanOrNull ?: false
            val relay = (conn["relay"] as? JsonPrimitive)?.booleanOrNull ?: false
            result += PlexServerChoice(
                name = name,
                uri = uri,
                local = local,
                relay = relay,
                accessToken = accessToken,
            )
        }
    }
    // Priorité : local direct → distant direct → relais
    return result.sortedWith(
        compareBy<PlexServerChoice>(
            { if (it.local && !it.relay) 0 else if (!it.relay) 1 else 2 },
            { it.name.lowercase() },
        )
    )
}
