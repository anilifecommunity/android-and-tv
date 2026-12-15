package com.anilili.ui.startup

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.backup.AppBackup
import com.anilili.data.backup.BackupDocument
import com.anilili.data.backup.BackupManager
import com.anilili.data.library.LibraryStartupState
import com.anilili.data.profiles.ProfileRecoveryPhase
import com.anilili.data.profiles.Profiles
import com.anilili.diagnostics.DiagnosticTrigger
import com.anilili.diagnostics.DiagnosticsShareManager
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ApplicationStartupGate(activity: Activity, onReady: () -> Unit, content: @Composable () -> Unit) {
    val state by AppGraph.applicationStartupState.collectAsState()
    val restartRequired by Profiles.restartRequired.collectAsState()
    val screens = rememberSaveableStateHolder()
    var admitted by remember(state) { mutableStateOf(false) }
    LaunchedEffect(state) {
        admitted = false
        if (state is LibraryStartupState.Ready) {
            try { onReady() }
            catch (error: Exception) { com.anilili.diagnostics.DiagnosticsLog.throwable("Ready intent action failed", error) }
            admitted = true
        } else if (state is LibraryStartupState.Failed) {
            runCatching { com.anilili.playback.PlaybackService.pauseActivePlayback() }
        }
    }
    if (restartRequired) {
        var message by remember { mutableStateOf<String?>(null) }
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 720.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Restart Anilife", style = MaterialTheme.typography.headlineMedium)
                MidnightHelper("The profile switch couldn't finish saving. Restart to check the saved profiles safely.")
                MidnightFilledAction("Restart Anilife", onClick = {
                    try { Profiles.restartAfterFailedSwitch(activity) }
                    catch (_: Exception) { message = "Restart couldn't open. Close and reopen Anilife." }
                }, destructive = false)
                message?.let { MidnightInlineNotice(it, tone = MidnightNoticeTone.WARNING) }
            }
        }
    } else if (state is LibraryStartupState.Ready && admitted) screens.SaveableStateProvider("ready-app", content)
    else ApplicationStartupScreen(activity, state, AppGraph::retryApplicationStartup)
}

/** No Home ViewModel, account request, source engine or remote image is created by this surface. */
@Composable
internal fun ApplicationStartupScreen(activity: Activity, state: LibraryStartupState, retry: () -> Unit) {
    val scope = rememberCoroutineScope()
    val pending by Profiles.pendingRecovery.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var document by remember { mutableStateOf<BackupDocument?>(null) }
    var name by remember { mutableStateOf("Restored viewer") }
    var discard by remember { mutableStateOf(false) }
    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true; message = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "This step could not finish. Check storage, then retry the pending recovery or choose the same backup again." }
            finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runAction {
            document = withContext(Dispatchers.IO) {
                activity.contentResolver.openInputStream(uri)?.use(AppBackup::read) ?: error("Backup could not be opened")
            }
        }
    }
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 720.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Anilife", style = MaterialTheme.typography.headlineLarge)
            if (state !is LibraryStartupState.Failed) {
                Text("Loading your profile and library…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            } else {
                Text("The app couldn't finish loading", style = MaterialTheme.typography.titleLarge)
                MidnightHelper("Retry loading, or recover a backup into a separate profile. Recovery keeps the original profile and files.")
                MidnightFilledAction(if (busy) "Working…" else "Retry loading", onClick = { if (!busy) retry() }, destructive = false)
                pending?.let { recovery ->
                    MidnightHelper(when (recovery.phase) {
                        ProfileRecoveryPhase.PREPARING -> "Recovery for ${recovery.profile.name} is unfinished."
                        ProfileRecoveryPhase.READY -> "${recovery.profile.name} is prepared. Restart to open it."
                        ProfileRecoveryPhase.DISCARDING -> "Recovery cleanup is unfinished. The original profile is kept."
                    })
                    if (recovery.phase == ProfileRecoveryPhase.READY) {
                        MidnightQuietAction("Restart into ${recovery.profile.name}", onClick = {
                            runAction { Profiles.restartRecoveredProfile(activity, AppGraph::hasStartupFailed) }
                        }, enabled = !busy)
                    } else if (recovery.phase == ProfileRecoveryPhase.PREPARING) {
                        MidnightQuietAction("Resume preparation", onClick = { runAction { Profiles.resumeRecovery() } }, enabled = !busy)
                    }
                    MidnightQuietAction(if (recovery.phase == ProfileRecoveryPhase.DISCARDING) "Finish discarding recovery" else "Discard prepared recovery",
                        onClick = { if (!busy) discard = true }, enabled = !busy)
                }
                if (pending?.phase != ProfileRecoveryPhase.DISCARDING && pending?.ready != true) {
                    MidnightQuietAction(if (pending == null) "Choose a backup" else "Choose the same backup again", onClick = {
                        if (!busy) try { picker.launch(arrayOf(AppBackup.MIME_TYPE, "application/octet-stream")) }
                        catch (_: ActivityNotFoundException) { message = "No file picker is installed. Copy a backup into the app's Backups folder, then use the latest local backup." }
                    }, enabled = !busy)
                    MidnightQuietAction("Use latest local backup", onClick = {
                        runAction {
                            document = withContext(Dispatchers.IO) {
                                val file = BackupManager.latestFallback(activity) ?: error("No backup in the app's Backups folder")
                                file.inputStream().use(AppBackup::read)
                            }
                        }
                    }, enabled = !busy)
                }
                MidnightQuietAction("Share diagnostics", onClick = {
                    runAction { message = DiagnosticsShareManager.share(activity, DiagnosticTrigger.MANUAL).userMessage() }
                }, enabled = !busy)
                message?.let { MidnightInlineNotice(it, tone = MidnightNoticeTone.WARNING) }
            }
        }
    }
    document?.let { selected ->
        val description = remember(selected) { selected.describe() }
        MidnightConfirmDialog(kicker = "Recovery", title = "Restore into a new profile?",
            body = "The backup holds $description. Original profile data is kept. The restored profile starts as a guest; sign in afterwards. Private source connections and downloaded files are not copied.",
            confirmText = if (busy) "Preparing…" else "Prepare restored profile", confirmEnabled = true, dismissEnabled = !busy,
            onConfirm = {
                runAction {
                    Profiles.prepareRecovery(selected, name)
                    document = null
                    message = "Recovery profile prepared. Restart to open it."
                }
            }, onDismiss = { if (!busy) document = null },
            details = {
                OutlinedTextField(value = pending?.profile?.name ?: name,
                    onValueChange = { name = it.take(32) }, label = { Text("Profile name") },
                    enabled = !busy && pending == null, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (selected.credentials != null) MidnightHelper("Sealed logins are left out of recovery. No passphrase is saved.")
                message?.let { MidnightInlineNotice(it, tone = MidnightNoticeTone.WARNING) }
            })
    }
    if (discard) MidnightConfirmDialog(kicker = "Recovery", title = "Discard this recovery?",
        body = "Only the prepared recovery profile is removed. Your original profile and files are kept.",
        confirmText = if (busy) "Discarding…" else "Discard recovery", confirmEnabled = true, dismissEnabled = !busy,
        onConfirm = { runAction { Profiles.discardRecovery(); discard = false } }, onDismiss = { if (!busy) discard = false })
}
