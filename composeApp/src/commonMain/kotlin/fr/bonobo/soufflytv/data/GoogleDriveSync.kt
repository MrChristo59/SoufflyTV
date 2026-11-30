package fr.bonobo.soufflytv.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fr.bonobo.soufflytv.platform.nowMillis
import fr.bonobo.soufflytv.platform.readSecureFile
import fr.bonobo.soufflytv.platform.writeSecureFile
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

private const val GDRIVE_SYNC_FILE = "soufflytv-sync.json"
// Le Device Flow Google (TV et appareils à saisie limitée) autorise drive.file (pas drive.appdata) :
// SoufflyTV n'a accès qu'au seul fichier chiffré qu'il crée lui-même.
private const val GDRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"

/** Code temporaire retourné par Google OAuth2 Device Flow (https://www.google.com/device). */
data class GoogleDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val intervalSec: Int,
)

/** Résultat d'un sondage du code appareil Google. */
sealed interface GooglePollResult {
    data object Pending : GooglePollResult
    data object SlowDown : GooglePollResult
    data class Authorized(val accessToken: String, val refreshToken: String, val expiresAt: Long) : GooglePollResult
    data class Failed(val message: String) : GooglePollResult
}

@Serializable
data class GoogleDriveConfig(
    /** Identifiants OAuth2 (type « TV et appareils à saisie limitée » dans Google Cloud Console). */
    val clientId: String = GoogleDriveDefaults.CLIENT_ID,
    val clientSecret: String = GoogleDriveDefaults.CLIENT_SECRET,
    val refreshToken: String = "",
    val accessToken: String = "",
    val expiresAt: Long = 0L,
    /** Mot de passe utilisé pour chiffrer/déchiffrer la sauvegarde (AES-256-GCM) avant envoi. */
    val syncPassword: String = "",
    /** Synchroniser automatiquement au démarrage et à chaque modification des sources. */
    val autoSync: Boolean = false,
    /** Horodatage (ms) de la dernière synchronisation réussie. */
    val lastSyncAt: Long = 0L,
) {
    val hasBuiltInCredentials: Boolean
        get() = GoogleDriveDefaults.CLIENT_ID.isNotBlank() && GoogleDriveDefaults.CLIENT_SECRET.isNotBlank()

    val hasCredentials: Boolean
        get() = clientId.isNotBlank() && clientSecret.isNotBlank()

    val isConnected: Boolean
        get() = hasCredentials && refreshToken.isNotBlank()

    val isReady: Boolean
        get() = isConnected && syncPassword.length >= AccountBackupCodec.MIN_PASSWORD_LENGTH
}

/** Stockage sécurisé de la configuration Google Drive (chiffré sur Android, droits 600 sur PC). */
class GoogleDriveStore(private val scope: CoroutineScope) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    var value by mutableStateOf(GoogleDriveConfig())
        private set

    suspend fun load() {
        val text = readSecureFile(FILE) ?: return
        val loaded = try {
            json.decodeFromString(GoogleDriveConfig.serializer(), text)
        } catch (_: Exception) {
            GoogleDriveConfig()
        }
        value = loaded.copy(
            clientId = loaded.clientId.ifBlank { GoogleDriveDefaults.CLIENT_ID },
            clientSecret = loaded.clientSecret.ifBlank { GoogleDriveDefaults.CLIENT_SECRET },
        )
    }

    fun save(config: GoogleDriveConfig) {
        value = config
        val encoded = json.encodeToString(GoogleDriveConfig.serializer(), config)
        scope.launch { writeSecureFile(FILE, encoded) }
    }

    fun disconnect() {
        save(value.copy(refreshToken = "", accessToken = "", expiresAt = 0L, autoSync = false))
    }

    companion object {
        private const val FILE = "gdrive.json"
    }
}

/** Construit un corps multipart/related pour créer le fichier chiffré sur Google Drive. */
internal fun buildDriveMultipartBody(boundary: String, fileName: String, content: String): String {
    val metadata = """{"name":"$fileName"}"""
    return buildString {
        append("--").append(boundary).append("\r\n")
        append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
        append(metadata).append("\r\n")
        append("--").append(boundary).append("\r\n")
        append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
        append(content).append("\r\n")
        append("--").append(boundary).append("--")
    }
}

/** Extrait l'identifiant du premier fichier retourné par /drive/v3/files. */
internal fun parseDriveFirstFileId(jsonText: String): String? {
    val obj = LenientJson.parseToJsonElement(jsonText) as? JsonObject ?: return null
    val files = obj["files"] as? JsonArray ?: return null
    return (files.firstOrNull() as? JsonObject)?.s("id")
}

/** Client Google Drive (OAuth2 Device Flow + appDataFolder). */
class GoogleDriveClient(private val http: HttpClient) {

    /** Étape 1 : demande un code à saisir sur https://www.google.com/device. */
    suspend fun requestDeviceCode(clientId: String): GoogleDeviceCode {
        val response = http.submitForm(
            url = "https://oauth2.googleapis.com/device/code",
            formParameters = Parameters.build {
                append("client_id", clientId.trim())
                append("scope", GDRIVE_SCOPE)
            },
        )
        val text = response.bodyAsText()
        val obj = runCatching { LenientJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (!response.status.isSuccess() || obj == null) {
            val detail = obj?.s("error_description") ?: obj?.s("error") ?: "HTTP ${response.status.value}"
            throw IptvException("Impossible d'obtenir un code Google : $detail")
        }
        val deviceCode = obj.s("device_code") ?: throw IptvException("device_code manquant")
        val userCode = obj.s("user_code") ?: throw IptvException("user_code manquant")
        val verificationUrl = obj.s("verification_url") ?: "https://www.google.com/device"
        val interval = (obj["interval"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(3) ?: 5
        return GoogleDeviceCode(deviceCode, userCode, verificationUrl, interval)
    }

    /** Étape 2 : vérifie si l'utilisateur a validé le code sur google.com/device. */
    suspend fun pollDeviceCode(clientId: String, clientSecret: String, deviceCode: String): GooglePollResult {
        val response = http.submitForm(
            url = "https://oauth2.googleapis.com/token",
            formParameters = Parameters.build {
                append("client_id", clientId.trim())
                append("client_secret", clientSecret.trim())
                append("device_code", deviceCode)
                append("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
            },
        )
        val text = response.bodyAsText()
        val obj = runCatching { LenientJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: return GooglePollResult.Failed("Réponse Google inattendue (${response.status.value})")
        if (response.status.isSuccess()) {
            val access = obj.s("access_token") ?: return GooglePollResult.Failed("access_token manquant")
            val refresh = obj.s("refresh_token") ?: return GooglePollResult.Failed("refresh_token manquant")
            val expiresIn = (obj["expires_in"] as? JsonPrimitive)?.longOrNull ?: 3600L
            return GooglePollResult.Authorized(access, refresh, nowMillis() + expiresIn * 1000L)
        }
        return when (obj.s("error")) {
            "authorization_pending" -> GooglePollResult.Pending
            "slow_down" -> GooglePollResult.SlowDown
            "access_denied" -> GooglePollResult.Failed("Accès refusé par l'utilisateur")
            "expired_token" -> GooglePollResult.Failed("Le code a expiré : redemande un nouveau code")
            else -> GooglePollResult.Failed(obj.s("error_description") ?: obj.s("error") ?: "Erreur Google (${response.status.value})")
        }
    }

    /** Retourne une config avec un access_token valide (rafraîchi si nécessaire). */
    private suspend fun ensureToken(config: GoogleDriveConfig): GoogleDriveConfig {
        if (!config.isConnected) throw IptvException("Compte Google Drive non connecté")
        if (config.accessToken.isNotBlank() && config.expiresAt > nowMillis() + 60_000L) {
            return config
        }
        val response = http.submitForm(
            url = "https://oauth2.googleapis.com/token",
            formParameters = Parameters.build {
                append("client_id", config.clientId.trim())
                append("client_secret", config.clientSecret.trim())
                append("refresh_token", config.refreshToken)
                append("grant_type", "refresh_token")
            },
        )
        val text = response.bodyAsText()
        val obj = runCatching { LenientJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (!response.status.isSuccess() || obj == null) {
            val detail = obj?.s("error_description") ?: obj?.s("error") ?: "HTTP ${response.status.value}"
            throw IptvException("Session Google expirée ($detail) : reconnecte Google Drive")
        }
        val access = obj.s("access_token") ?: throw IptvException("Jeton Google invalide")
        val expiresIn = (obj["expires_in"] as? JsonPrimitive)?.longOrNull ?: 3600L
        return config.copy(accessToken = access, expiresAt = nowMillis() + expiresIn * 1000L)
    }

    private suspend fun findSyncFileId(accessToken: String): String? {
        val response = http.get("https://www.googleapis.com/drive/v3/files") {
            header("Authorization", "Bearer $accessToken")
            parameter("q", "name='$GDRIVE_SYNC_FILE' and trashed=false")
            parameter("fields", "files(id,modifiedTime)")
            parameter("pageSize", "1")
        }
        if (!response.status.isSuccess()) {
            throw IptvException("Lecture Google Drive impossible (${response.status.value})")
        }
        return parseDriveFirstFileId(response.bodyAsText())
    }

    /** Envoie le fichier chiffré sur Google Drive (appDataFolder) et retourne la config mise à jour. */
    suspend fun push(config: GoogleDriveConfig, encryptedContent: String): GoogleDriveConfig {
        val fresh = ensureToken(config)
        val existingId = findSyncFileId(fresh.accessToken)
        if (existingId != null) {
            val response = http.patch("https://www.googleapis.com/upload/drive/v3/files/$existingId") {
                header("Authorization", "Bearer ${fresh.accessToken}")
                parameter("uploadType", "media")
                contentType(ContentType.Application.Json)
                setBody(encryptedContent)
            }
            if (!response.status.isSuccess()) {
                throw IptvException("Envoi Google Drive impossible (${response.status.value})")
            }
        } else {
            val boundary = "soufflytv_sync_boundary_${nowMillis()}"
            val body = buildDriveMultipartBody(boundary, GDRIVE_SYNC_FILE, encryptedContent)
            val response = http.post("https://www.googleapis.com/upload/drive/v3/files") {
                header("Authorization", "Bearer ${fresh.accessToken}")
                parameter("uploadType", "multipart")
                header("Content-Type", "multipart/related; boundary=$boundary")
                setBody(body)
            }
            if (!response.status.isSuccess()) {
                throw IptvException("Création du fichier Google Drive impossible (${response.status.value})")
            }
        }
        return fresh.copy(lastSyncAt = nowMillis())
    }

    /** Télécharge le fichier chiffré depuis Google Drive ; null s'il n'existe pas encore. */
    suspend fun pull(config: GoogleDriveConfig): Pair<GoogleDriveConfig, String?> {
        val fresh = ensureToken(config)
        val fileId = findSyncFileId(fresh.accessToken) ?: return fresh to null
        val response = http.get("https://www.googleapis.com/drive/v3/files/$fileId") {
            header("Authorization", "Bearer ${fresh.accessToken}")
            parameter("alt", "media")
        }
        if (!response.status.isSuccess()) {
            throw IptvException("Téléchargement Google Drive impossible (${response.status.value})")
        }
        return fresh.copy(lastSyncAt = nowMillis()) to response.bodyAsText()
    }
}
