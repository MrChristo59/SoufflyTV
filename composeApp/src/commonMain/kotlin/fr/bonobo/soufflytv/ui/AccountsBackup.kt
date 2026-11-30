package fr.bonobo.soufflytv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.bonobo.soufflytv.AppState
import fr.bonobo.soufflytv.data.AccountBackupCodec
import fr.bonobo.soufflytv.data.BackupException
import fr.bonobo.soufflytv.data.GoogleDeviceCode
import fr.bonobo.soufflytv.data.GoogleDriveConfig
import fr.bonobo.soufflytv.data.GooglePollResult
import fr.bonobo.soufflytv.data.backupFileName
import fr.bonobo.soufflytv.data.hostOf
import fr.bonobo.soufflytv.data.toUserMessage
import fr.bonobo.soufflytv.platform.SaveResult
import fr.bonobo.soufflytv.platform.formatClock
import fr.bonobo.soufflytv.platform.formatDay
import fr.bonobo.soufflytv.platform.nowMillis
import fr.bonobo.soufflytv.platform.rememberFilePicker
import fr.bonobo.soufflytv.platform.rememberFileSaver
import fr.bonobo.soufflytv.platform.rememberUrlOpener
import fr.bonobo.soufflytv.ui.theme.Cm
import fr.bonobo.soufflytv.ui.theme.MonoLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private sealed interface BackupStep {
    data object Export : BackupStep
    data object ImportChoice : BackupStep
    data object ImportLink : BackupStep
    data class ImportPassword(val fileName: String, val content: String) : BackupStep
}

/**
 * Réglages → Comptes : sauvegarde chiffrée des sources dans un fichier, et restauration
 * depuis un fichier ou depuis un lien (TV sans explorateur de fichiers).
 */
@Composable
fun AccountsBackupSection(state: AppState) {
    val sources by state.sources.collectAsState()
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<BackupStep?>(null) }
    var busy by remember { mutableStateOf(false) }
    var dialogError by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<Pair<String, Boolean>?>(null) } // message, erreur ?

    fun open(next: BackupStep?) {
        step = next
        dialogError = null
    }

    val saver = rememberFileSaver { result ->
        status = when (result) {
            is SaveResult.Saved -> "Sauvegarde enregistrée : ${result.where}" to false
            SaveResult.Cancelled -> null
            is SaveResult.Failed -> result.message to true
        }
    }
    val picker = rememberFilePicker(title = "Choisir une sauvegarde SoufflyTV") { picked ->
        if (picked != null) open(BackupStep.ImportPassword(picked.name, picked.content))
    }

    Text(
        "Garde une copie chiffrée de tes comptes (M3U, Xtream, portails MAC) — et, si tu veux, de tes favoris, " +
            "historique, filtres, rappels et réglages — pour tout retrouver après une réinstallation " +
            "ou passer d'un appareil à l'autre.",
        color = Cm.TextMuted,
        fontSize = 12.sp,
        modifier = Modifier.padding(horizontal = 14.dp),
    )
    Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(enabled = sources.isNotEmpty(), onClick = { open(BackupStep.Export) }) {
            Text("Sauvegarder")
        }
        OutlinedButton(onClick = { open(BackupStep.ImportChoice) }) { Text("Restaurer") }
    }
    status?.let { (message, isError) ->
        Text(
            message,
            color = if (isError) Cm.Error else Cm.Success,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 14.dp),
        )
    }

    when (val current = step) {
        null -> Unit

        BackupStep.Export -> {
            var full by remember { mutableStateOf(true) }
            var password by remember { mutableStateOf("") }
            var confirm by remember { mutableStateOf("") }
            val tooShort = password.length < AccountBackupCodec.MIN_PASSWORD_LENGTH
            val mismatch = confirm.isNotEmpty() && confirm != password
            BackupDialog(
                title = "Sauvegarder ${sources.size} compte${if (sources.size > 1) "s" else ""}",
                busy = busy,
                error = dialogError,
                confirmLabel = "Enregistrer",
                confirmEnabled = !tooShort && confirm == password,
                onConfirm = {
                    busy = true
                    scope.launch {
                        try {
                            val content = state.exportAccounts(password, full)
                            open(null)
                            saver(backupFileName(nowMillis(), full), content)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            dialogError = e.toUserMessage()
                        } finally {
                            busy = false
                        }
                    }
                },
                onDismiss = { open(null) },
            ) {
                // Sauvegarde complète ou comptes seulement
                Row(
                    Modifier.fillMaxWidth().tvClickable { full = !full }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = full,
                        onCheckedChange = null,
                        colors = CheckboxDefaults.colors(checkedColor = Cm.Cyan, checkmarkColor = Cm.OnCyan),
                    )
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text("Sauvegarde complète", color = Cm.Text, fontSize = 14.sp)
                        Text(
                            "Avec favoris, historique et reprises, filtres, rappels et réglages",
                            color = Cm.TextMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
                Text(
                    "Choisis un mot de passe d'au moins ${AccountBackupCodec.MIN_PASSWORD_LENGTH} caractères. " +
                        "Il sera demandé pour restaurer : sans lui, la sauvegarde est illisible, même pour toi.",
                    color = Cm.TextMuted,
                    fontSize = 13.sp,
                )
                PasswordField("Mot de passe de la sauvegarde", password) { password = it }
                PasswordField(
                    "Confirmer le mot de passe", confirm,
                    error = if (mismatch) "Les deux mots de passe sont différents" else null,
                ) { confirm = it }
            }
        }

        BackupStep.ImportChoice -> BackupDialog(
            title = "Restaurer des comptes",
            busy = false,
            error = dialogError,
            confirmLabel = null,
            confirmEnabled = false,
            onConfirm = {},
            onDismiss = { open(null) },
        ) {
            Text(
                "Les comptes de la sauvegarde sont ajoutés à ceux déjà présents ; un compte déjà présent est mis à jour. " +
                    "Une sauvegarde complète ajoute aussi favoris, historique, filtres et rappels, et reprend les réglages " +
                    "(sauf ceux propres à cet appareil).",
                color = Cm.TextMuted,
                fontSize = 13.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = {
                    if (!picker()) {
                        dialogError = "Pas d'explorateur de fichiers sur cet appareil : passe par un lien"
                        step = BackupStep.ImportLink
                    }
                }) { Text("Depuis un fichier") }
                OutlinedButton(onClick = { open(BackupStep.ImportLink) }) { Text("Depuis un lien") }
            }
        }

        BackupStep.ImportLink -> {
            var url by remember { mutableStateOf("") }
            BackupDialog(
                title = "Restaurer depuis un lien",
                busy = busy,
                error = dialogError,
                confirmLabel = "Télécharger",
                confirmEnabled = url.isNotBlank(),
                onConfirm = {
                    busy = true
                    dialogError = null
                    scope.launch {
                        try {
                            val content = state.downloadText(url.trim())
                            open(BackupStep.ImportPassword(hostOf(url.trim()), content))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            dialogError = "Téléchargement impossible : ${e.toUserMessage()}"
                        } finally {
                            busy = false
                        }
                    }
                },
                onDismiss = { open(null) },
            ) {
                Text(
                    "Pratique pour une TV : dépose le fichier de sauvegarde sur un site ou un serveur à toi, " +
                        "puis saisis son adresse ici. Le fichier reste illisible sans le mot de passe.",
                    color = Cm.TextMuted,
                    fontSize = 13.sp,
                )
                RemoteTextField(
                    value = url,
                    onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = "Adresse du fichier",
                    placeholder = "https://exemple.com/SoufflyTV-comptes.json",
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
            }
        }

        is BackupStep.ImportPassword -> {
            var password by remember(current) { mutableStateOf("") }
            BackupDialog(
                title = "Restaurer « ${current.fileName} »",
                busy = busy,
                error = dialogError,
                confirmLabel = "Restaurer",
                confirmEnabled = password.isNotEmpty(),
                onConfirm = {
                    busy = true
                    dialogError = null
                    scope.launch {
                        try {
                            val summary = state.importAccounts(current.content, password)
                            open(null)
                            val total = summary.added + summary.updated
                            status = buildString {
                                append("$total compte${if (total > 1) "s" else ""} restauré${if (total > 1) "s" else ""}")
                                if (summary.added > 0 && summary.updated > 0) {
                                    append(" (${summary.added} ajouté${if (summary.added > 1) "s" else ""}, ")
                                    append("${summary.updated} mis à jour)")
                                }
                                if (summary.full) append(", avec favoris, historique, filtres, rappels et réglages")
                            } to false
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: BackupException) {
                            dialogError = e.message
                        } catch (e: Throwable) {
                            dialogError = e.toUserMessage()
                        } finally {
                            busy = false
                        }
                    }
                },
                onDismiss = { open(null) },
            ) {
                Text("Mot de passe choisi lors de la sauvegarde :", color = Cm.TextMuted, fontSize = 13.sp)
                PasswordField("Mot de passe de la sauvegarde", password) { password = it }
            }
        }
    }

    HorizontalDivider(color = Cm.Outline, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
    GoogleDriveSyncSection(state)
}

@Composable
private fun GoogleDriveSyncSection(state: AppState) {
    val sources by state.sources.collectAsState()
    val config = state.googleDrive.value
    val scope = rememberCoroutineScope()
    val openUrl = rememberUrlOpener()
    var showConfig by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    SectionLabel("SYNCHRONISATION GOOGLE DRIVE", Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
    Text(
        "Synchronise tes sources, favoris, historique et reprises entre tes appareils (PC, mobile, Android TV) " +
            "via ton Google Drive (espace privé de l'appli, toujours chiffré).",
        color = Cm.TextMuted,
        fontSize = 12.sp,
        modifier = Modifier.padding(horizontal = 14.dp),
    )
    if (config.isConnected) {
        val last = if (config.lastSyncAt > 0L) {
            " · dernière synchro : ${formatDay(config.lastSyncAt)} à ${formatClock(config.lastSyncAt)}"
        } else ""
        val auto = if (config.autoSync) " · auto" else ""
        Text(
            "Compte Google connecté$auto$last",
            color = Cm.Cyan,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
    }

    Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(enabled = !busy, onClick = { showConfig = true }) {
            Text(if (config.isConnected) "Configurer" else "Connecter Google Drive")
        }
        if (config.isReady) {
            OutlinedButton(
                enabled = !busy && sources.isNotEmpty(),
                onClick = {
                    busy = true
                    status = null
                    scope.launch {
                        status = try {
                            state.pushGoogleDrive() to false
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            e.toUserMessage() to true
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text("Envoyer") }

            OutlinedButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    status = null
                    scope.launch {
                        status = try {
                            val summary = state.pullGoogleDrive()
                            val total = summary.added + summary.updated
                            buildString {
                                append("$total compte${if (total > 1) "s" else ""} synchronisé${if (total > 1) "s" else ""}")
                                if (summary.added > 0 && summary.updated > 0) {
                                    append(" (${summary.added} ajouté${if (summary.added > 1) "s" else ""}, ${summary.updated} mis à jour)")
                                }
                            } to false
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: BackupException) {
                            (e.message ?: "Mot de passe de chiffrement incorrect") to true
                        } catch (e: Throwable) {
                            e.toUserMessage() to true
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text("Récupérer") }
        }
    }

    if (busy) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), color = Cm.Cyan, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text("Synchronisation Google Drive en cours…", color = Cm.TextMuted, fontSize = 13.sp)
        }
    }
    status?.let { (message, isError) ->
        Text(
            message,
            color = if (isError) Cm.Error else Cm.Success,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }

    if (showConfig) {
        var clientId by remember { mutableStateOf(config.clientId) }
        var clientSecret by remember { mutableStateOf(config.clientSecret) }
        var refreshToken by remember { mutableStateOf(config.refreshToken) }
        var accessToken by remember { mutableStateOf(config.accessToken) }
        var expiresAt by remember { mutableStateOf(config.expiresAt) }
        var syncPassword by remember { mutableStateOf(config.syncPassword) }
        var autoSync by remember { mutableStateOf(config.autoSync) }
        var showOAuthFields by remember { mutableStateOf(!config.hasBuiltInCredentials) }

        var deviceCode by remember { mutableStateOf<GoogleDeviceCode?>(null) }
        var codeLoading by remember { mutableStateOf(false) }
        var codeError by remember { mutableStateOf<String?>(null) }

        // Polling du code appareil Google (https://www.google.com/device)
        LaunchedEffect(deviceCode) {
            val dc = deviceCode ?: return@LaunchedEffect
            var intervalMs = dc.intervalSec * 1000L
            while (true) {
                delay(intervalMs)
                val poll = try {
                    state.pollGoogleDeviceCode(clientId, clientSecret, dc.deviceCode)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    GooglePollResult.Failed(e.toUserMessage())
                }
                when (poll) {
                    GooglePollResult.Pending -> Unit
                    GooglePollResult.SlowDown -> intervalMs += 5_000L
                    is GooglePollResult.Authorized -> {
                        accessToken = poll.accessToken
                        refreshToken = poll.refreshToken
                        expiresAt = poll.expiresAt
                        codeError = null
                        deviceCode = null
                        break
                    }
                    is GooglePollResult.Failed -> {
                        codeError = poll.message
                        deviceCode = null
                        break
                    }
                }
            }
        }

        val draft = GoogleDriveConfig(
            clientId = clientId.trim(),
            clientSecret = clientSecret.trim(),
            refreshToken = refreshToken,
            accessToken = accessToken,
            expiresAt = expiresAt,
            syncPassword = syncPassword,
            autoSync = autoSync,
            lastSyncAt = config.lastSyncAt,
        )
        val syncPwdShort = syncPassword.isNotEmpty() && syncPassword.length < AccountBackupCodec.MIN_PASSWORD_LENGTH

        AppAlertDialog(
            onDismissRequest = { if (!codeLoading) showConfig = false },
            title = "Synchronisation Google Drive",
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (showOAuthFields) {
                        Text(
                            "Crée un identifiant OAuth2 gratuit (type « TV et appareils à saisie limitée ») dans Google Cloud Console " +
                                "avec l'API Google Drive activée, puis connecte ton compte par code.",
                            color = Cm.TextMuted,
                            fontSize = 12.sp,
                        )
                        RemoteTextField(
                            value = clientId,
                            onValueChange = { clientId = it; codeError = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = "Client ID OAuth Google",
                            placeholder = "xxxx.apps.googleusercontent.com",
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrectEnabled = false),
                        )
                        PasswordField("Client Secret OAuth Google", clientSecret) { clientSecret = it; codeError = null }
                    } else {
                        Text(
                            "Connecte ton compte Google en 1 clic par code sur google.com/device, puis choisis un mot de passe de chiffrement.",
                            color = Cm.TextMuted,
                            fontSize = 12.sp,
                        )
                        TextButton(onClick = { showOAuthFields = true }) {
                            Text("Modifier les identifiants OAuth", fontSize = 12.sp)
                        }
                    }

                    val boxShape = RoundedCornerShape(10.dp)
                    Column(
                        Modifier.fillMaxWidth()
                            .border(1.dp, Cm.Outline, boxShape)
                            .background(Cm.Surface, boxShape)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when {
                            codeLoading -> Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(16.dp), color = Cm.Cyan, strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text("Demande d'un code à Google…", color = Cm.TextMuted, fontSize = 13.sp)
                            }
                            deviceCode != null -> {
                                val dc = deviceCode!!
                                Text("Rends-toi sur ${dc.verificationUrl} et saisis ce code :", color = Cm.Text, fontSize = 13.sp)
                                Text(
                                    dc.userCode,
                                    style = MonoLabel,
                                    color = Cm.Cyan,
                                    fontSize = 24.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 3.sp,
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(14.dp), color = Cm.Cyan, strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("En attente de validation…", color = Cm.TextMuted, fontSize = 12.sp)
                                }
                                OutlinedButton(onClick = { openUrl(dc.verificationUrl) }) {
                                    Text("Ouvrir google.com/device")
                                }
                            }
                            refreshToken.isNotBlank() -> {
                                Text("Compte Google autorisé ✓", color = Cm.Success, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                TextButton(onClick = {
                                    refreshToken = ""
                                    accessToken = ""
                                    expiresAt = 0L
                                }) { Text("Déconnecter ce compte", color = Cm.Error) }
                            }
                            else -> {
                                OutlinedButton(
                                    enabled = clientId.isNotBlank() && clientSecret.isNotBlank(),
                                    onClick = {
                                        scope.launch {
                                            codeLoading = true
                                            codeError = null
                                            try {
                                                deviceCode = state.requestGoogleDeviceCode(clientId)
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Throwable) {
                                                codeError = e.toUserMessage()
                                            } finally {
                                                codeLoading = false
                                            }
                                        }
                                    },
                                ) { Text("Obtenir un code Google") }
                            }
                        }
                        codeError?.let { Text(it, color = Cm.Error, fontSize = 12.sp) }
                    }

                    PasswordField(
                        "Mot de passe de chiffrement",
                        syncPassword,
                        error = if (syncPwdShort) "Au moins ${AccountBackupCodec.MIN_PASSWORD_LENGTH} caractères" else null,
                    ) { syncPassword = it }

                    Row(
                        Modifier.tvClickable { autoSync = !autoSync }.padding(end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = autoSync,
                            onCheckedChange = null,
                            colors = CheckboxDefaults.colors(checkedColor = Cm.Cyan, checkmarkColor = Cm.OnCyan),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Synchronisation automatique (au démarrage et après modification)", color = Cm.Text, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = draft.isReady && !codeLoading,
                    onClick = {
                        state.googleDrive.save(draft)
                        showConfig = false
                        status = "Google Drive configuré et prêt à synchroniser" to false
                    },
                ) { Text("Enregistrer") }
            },
            dismissButton = {
                TextButton(enabled = !codeLoading, onClick = { showConfig = false }) { Text("Annuler") }
            },
        )
    }
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun BackupDialog(
    title: String,
    busy: Boolean,
    error: String?,
    confirmLabel: String?,
    confirmEnabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    AppAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = title,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                content()
                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), color = Cm.Cyan, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Patiente…", color = Cm.TextMuted, fontSize = 13.sp)
                    }
                }
                if (error != null) Text(error, color = Cm.Error, fontSize = 13.sp)
            }
        },
        confirmButton = {
            if (confirmLabel != null) {
                TextButton(enabled = confirmEnabled && !busy, onClick = onConfirm) { Text(confirmLabel) }
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(if (confirmLabel == null) "Fermer" else "Annuler") }
        },
    )
}

@Composable
private fun PasswordField(label: String, value: String, error: String? = null, onChange: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    Column {
        RemoteTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth(),
            label = label,
            hidden = !visible,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (visible) KeyboardType.Text else KeyboardType.Password,
                autoCorrectEnabled = false,
            ),
            isError = error != null,
            supporting = error,
        )
        Row(
            Modifier.padding(top = 2.dp).tvClickable { visible = !visible }.padding(end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = visible,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(checkedColor = Cm.Cyan, checkmarkColor = Cm.OnCyan),
            )
            Spacer(Modifier.width(6.dp))
            Text("Afficher", color = Cm.Text, fontSize = 13.sp)
        }
    }
}
