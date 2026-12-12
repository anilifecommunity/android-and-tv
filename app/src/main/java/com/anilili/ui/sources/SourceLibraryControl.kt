package com.anilili.ui.sources

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.library.SOURCE_LIBRARY_STATUSES
import com.anilili.data.library.SourceLibraryEntry
import com.anilili.data.model.MediaKind
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun sourceLibraryStatusLabel(kind: MediaKind?, status: String?): String {
    val reading = kind in setOf(MediaKind.MANGA, MediaKind.COMIC, MediaKind.NOVEL)
    return when (status) {
        "CURRENT" -> if (kind == null) "In progress" else if (reading) "Reading" else "Watching"
        "PLANNING" -> if (kind == null) "Planned" else if (reading) "Plan to read" else "Watchlist"
        "COMPLETED" -> "Completed"
        "PAUSED" -> "Paused"
        "DROPPED" -> "Dropped"
        "REPEATING" -> if (kind == null) "Repeating" else if (reading) "Re-reading" else "Re-watching"
        else -> "Not listed"
    }
}

@Composable
internal fun SourceLibraryControl(source: InstalledExtensionSource, item: SourceMediaItem, enabled: Boolean, expectedAccount: AccountScope? = null) {
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    val profile by Profiles.activeId.collectAsState()
    val configuration by SettingsStore.extensionConfigurationRevision.collectAsState()
    var row by remember(item) { mutableStateOf<SourceLibraryEntry?>(null) }
    var account by remember(item) { mutableStateOf<AccountScope?>(null) }
    var loadedRevision by remember(item) { mutableStateOf<Long?>(null) }
    var choosing by remember(item) { mutableStateOf(false) }
    var saving by remember(item) { mutableStateOf(false) }
    var message by remember(item) { mutableStateOf<String?>(null) }
    var retry by remember(item) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(item, profile, revision, configuration, retry) {
        account = null; loadedRevision = null
        try {
            val captured = AppGraph.mediaDatabase.accountScope(item.profileId)
            check(expectedAccount == null || expectedAccount == captured)
            AppGraph.requireReadingAccount(captured)
            row = AppGraph.sourceLibrary.get(captured, item.ref)
            AppGraph.requireReadingAccount(captured)
            account = captured; loadedRevision = revision
            message = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { message = "Library state could not be loaded. Retry or return to Sources." }
    }
    fun write(status: String?) {
        val captured = account ?: return
        if (!enabled || saving || loadedRevision != revision || (profile ?: "default") != item.profileId) return
        if (IncognitoMode.on) { message = "Turn off incognito to change saved source titles."; return }
        saving = true; message = null
        scope.launch {
            try {
                AppGraph.requireReadingAccount(captured)
                check(expectedAccount == null || expectedAccount == captured)
                val recorded = if (status == null) AppGraph.sourceLibrary.remove(captured, item.ref)
                else {
                    check(AppGraph.sourceRegistry.installedSources().any { it == source })
                    AppGraph.sourceSessions.requireCurrent(SourceResourceAuthority(source, item.profileId,
                        AppGraph.sourceRegistry.installedAuthority(source.ownerKey), requireNotNull(item.configurationSha256)))
                    AppGraph.sourceLibrary.save(captured, source, item, status)
                }
                AppGraph.requireReadingAccount(captured)
                if (recorded) choosing = false
                else message = "The change was not saved because incognito was enabled."
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "The library change could not be saved. Check storage and source settings, then retry." }
            finally { saving = false }
        }
    }
    MidnightQuietAction(if (row?.saved == true) "My List: ${sourceLibraryStatusLabel(item.ref.kind, row?.status)}" else "Save to My List",
        { choosing = true }, enabled = enabled && !saving && loadedRevision == revision && account != null)
    message?.let {
        Text(it)
        MidnightQuietAction("Retry library", { retry++ }, enabled = !saving)
    }
    if (choosing) MidnightDialogHost(onDismiss = { choosing = false }, canDismiss = !saving,
        header = { Text("My List") }) {
        SOURCE_LIBRARY_STATUSES.forEach { status ->
            MidnightChoiceRow(sourceLibraryStatusLabel(item.ref.kind, status), row?.saved == true && row?.status == status,
                { write(status) }, enabled = !saving)
        }
        if (row?.saved == true) MidnightQuietAction("Remove from My List", { write(null) }, enabled = !saving, destructive = true)
        message?.let { Text(it) }
    }
}
