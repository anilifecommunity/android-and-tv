package com.anilili.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.anilili.data.backup.*
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** The same durable, scoped restore decision for phone and D-pad users. */
@Composable
internal fun BackupRestoreDialog(document: BackupDocument, busy: Boolean, onBusyChange: (Boolean) -> Unit,
    onRestored: (RestoreSummary) -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var policy by remember(document) { mutableStateOf(BackupTitlePolicy.KEEP_DEVICE) }
    var prepared by remember(document) { mutableStateOf<PreparedBackupRestore?>(null) }
    var previewError by remember(document) { mutableStateOf<String?>(null) }
    var restoreError by remember(document) { mutableStateOf<String?>(null) }
    var passphrase by remember(document) { mutableStateOf("") }
    var attempt by remember(document) { mutableIntStateOf(0) }
    var checking by remember(document) { mutableStateOf(true) }
    LaunchedEffect(document, policy, attempt) {
        checking = true; previewError = null
        try { prepared = withContext(Dispatchers.IO) { BackupManager.preview(document, policy) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { previewError = error.message ?: "The backup could not be checked. Try again." }
        finally { checking = false }
    }
    val preview = prepared?.preview
    val services = document.credentials?.services.orEmpty()
    val hasCredentials = document.credentials != null
    MidnightConfirmDialog(
        kicker = "Data", title = "Restore this backup?",
        body = buildString {
            append("It holds ${document.describe()}")
            document.createdAt.takeIf { it > 0 }?.let {
                append(", saved ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))}")
            }
            append(". Settings are replaced. Lists merge by their stable identity and keep existing order. Downloaded files and private source connections are not included.")
            if (hasCredentials) append(" Sealed logins are applied only if you enter the backup passphrase; they may change the accounts linked here.")
        },
        confirmText = if (busy) "Restoring…" else "Restore",
        confirmEnabled = prepared != null && !checking && prepared?.policy == policy && previewError == null,
        dismissEnabled = !busy,
        onDismiss = { if (!busy) { passphrase = ""; onDismiss() } },
        onConfirm = confirm@ {
            if (busy) return@confirm
            val accepted = prepared ?: return@confirm
            if (checking || accepted.policy != policy || previewError != null) return@confirm
            onBusyChange(true); restoreError = null
            scope.launch {
                try {
                    val result = BackupManager.restore(accepted, passphrase.takeIf(String::isNotBlank))
                    passphrase = ""; onRestored(result)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    restoreError = error.message ?: "Restore failed. Review the backup and try again."
                    attempt++ // A fresh preview is required after any stale scope, playback or storage change.
                } finally { onBusyChange(false) }
            }
        },
        details = {
            if (preview != null) {
                MidnightHelper("${preview.newTitles} new titles · ${preview.existingTitles} titles already on this device")
                MidnightChoiceRow("Keep existing titles", selected = policy == BackupTitlePolicy.KEEP_DEVICE,
                    subtitle = "Add new titles; keep this device's existing saves, watched marks and episode/chapter positions.",
                    enabled = !busy, claimInitialFocus = false,
                    onSelect = { if (!busy) policy = BackupTitlePolicy.KEEP_DEVICE })
                MidnightChoiceRow("Use backup title state", selected = policy == BackupTitlePolicy.USE_BACKUP,
                    subtitle = "Replace existing titles' saves, watched marks and exact episode/chapter positions with the backup.",
                    enabled = !busy, claimInitialFocus = false,
                    onSelect = { if (!busy) policy = BackupTitlePolicy.USE_BACKUP })
                if (preview.sourceTitles > 0) MidnightHelper("${preview.sourceTitles} source titles keep their exact IDs and progress. Install or reconnect their original sources as needed.")
                if (preview.renamedLists.isNotEmpty()) {
                    MidnightHelper("${preview.renamedLists.size} incoming lists need a restored-name suffix to preserve existing lists.")
                    preview.renamedLists.take(8).forEach { MidnightHelper(it.take(160)) }
                }
            }
            if (checking) MidnightHelper("Checking the complete backup and current library…")
            previewError?.let {
                MidnightInlineNotice(it, tone = MidnightNoticeTone.ERROR)
                MidnightQuietAction("Check again", onClick = { if (!busy) attempt++ }, enabled = !busy)
            }
            if (hasCredentials) {
                OutlinedTextField(value = passphrase, onValueChange = { passphrase = it; restoreError = null },
                    label = { Text("Backup passphrase") }, enabled = !busy, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                MidnightHelper("Leave it blank to restore everything except logins.")
                if (BackupCredentials.SERVICE_MAL in services) MidnightHelper("MyAnimeList hand-offs work once and may have expired.")
            }
            restoreError?.let { MidnightInlineNotice(it, tone = MidnightNoticeTone.ERROR) }
            if (busy) MidnightHelper("Saving the library, then applying settings and any selected logins…")
        },
    )
}
