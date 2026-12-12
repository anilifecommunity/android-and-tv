package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.extensions.InstalledExtensionSource
import com.anilili.data.library.*
import com.anilili.data.model.MediaKind
import com.anilili.data.model.ReadingDownload
import com.anilili.data.model.READING_DOWNLOAD_KINDS
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.components.PageSearch
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

private data class LibraryRequest(val profile: String, val revision: Long, val kind: MediaKind?, val offset: Int,
    val query: String, val status: String?, val hideAdult: Boolean, val history: Boolean)
private class LibraryLoad(val request: LibraryRequest, val account: AccountScope?,
    val page: SourceLibraryPage?, val error: String? = null)
private class LibrarySelection(val source: InstalledExtensionSource, val saved: SavedSourceItem, val account: AccountScope, val resume: Boolean)
private class OfflineSelection(val account: AccountScope, val record: ReadingDownload? = null)

@Composable
internal fun SourceLibraryDialog(onDismiss: () -> Unit, onVideoReady: () -> Unit) {
    val selectedProfile by Profiles.activeId.collectAsState()
    val profile = selectedProfile ?: "default"
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    val hideAdult by SettingsStore.hideAdultContent.collectAsState()
    var kindName by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var status by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var query by rememberSaveable(profile) { mutableStateOf("") }
    var history by rememberSaveable(profile) { mutableStateOf(false) }
    var cursors by rememberSaveable(profile, kindName, status, query, history, hideAdult) { mutableStateOf(listOf(0)) }
    val offset = cursors.last()
    val kind = MediaKind.entries.firstOrNull { it.name == kindName }
    var retry by remember(profile) { mutableIntStateOf(0) }
    var opening by remember(profile) { mutableStateOf(false) }
    var message by remember(profile) { mutableStateOf<String?>(null) }
    var selected by remember(profile) { mutableStateOf<LibrarySelection?>(null) }
    var offline by remember(profile) { mutableStateOf<OfflineSelection?>(null) }
    var statusPicker by remember { mutableStateOf(false) }
    offline?.let { selection ->
        key(selection.account, selection.record?.id) {
            com.anilili.ui.downloads.ReadingDownloadsScreen({ offline = null }, initialDownload = selection.record, initialAccount = selection.account)
        }
        return
    }
    selected?.let { selection ->
        key(selection.source.ownerKey, selection.source.lifecycle, selection.saved.item.ref.target, selection.account, selection.resume) {
            SourceBrowseDialog(selection.source, { selected = null }, onVideoReady = onVideoReady, initialItem = selection.saved.item,
                initialAccount = selection.account, initialUnitId = if (selection.resume) selection.saved.unitId else null)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val request = LibraryRequest(profile, revision, kind, offset, query, status, hideAdult, history)
    val load by produceState<LibraryLoad?>(null, request, retry) {
        try {
            val account = AppGraph.mediaDatabase.accountScope(profile)
            AppGraph.requireReadingAccount(account)
            var cursor = offset
            var page: SourceLibraryPage
            do {
                page = AppGraph.sourceLibrary.page(account, kind, cursor, hideAdult = hideAdult, query = query, status = status, history = history)
                cursor = page.nextOffset ?: cursor
                yield()
            } while (page.entries.isEmpty() && page.nextOffset != null)
            AppGraph.requireReadingAccount(account)
            value = LibraryLoad(request, account, page)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { value = LibraryLoad(request, null, null, "The source library could not be loaded. Check available storage and retry.") }
    }
    val current = load?.takeIf { it.request == request }
    val entries = current?.page?.entries.orEmpty().filter { !hideAdult || it.isAdult == false }
    fun open(row: SourceLibraryEntry, resume: Boolean) {
        val account = current?.account ?: return
        if (opening) return
        opening = true; message = null
        scope.launch {
            try {
                AppGraph.requireReadingAccount(account)
                if (resume && row.ref.kind in READING_DOWNLOAD_KINDS && row.unitId != null) {
                    val copies = AppGraph.readingDownloads.forUnit(account, row.ref, row.unitId, hideAdult)
                    AppGraph.requireReadingAccount(account)
                    if (copies.size == 1) { offline = OfflineSelection(account, copies.single()); return@launch }
                    if (copies.size > 1) { message = "More than one saved copy matches this chapter. Open Reading downloads to choose a copy."; return@launch }
                }
                val saved = AppGraph.sourceLibrary.open(account, row.ref)
                if (saved == null) message = "Reconnect this title from its original source on this device."
                else {
                    val installed = AppGraph.sourceRegistry.installedSources().firstOrNull { it.ownerKey == saved.ownerKey && it.active }
                    AppGraph.requireReadingAccount(account)
                    if (installed == null) message = "The saved source is not installed. Return to Sources to restore it."
                    else selected = LibrarySelection(installed, saved, account, resume)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "This title could not be opened. Review its original source and settings, then retry." }
            finally { opening = false }
        }
    }
    val dismiss = { if (!opening) onDismiss() }
    MidnightPage(onDismiss = dismiss) {
        Text("Source library", style = MaterialTheme.typography.headlineSmall)
        MidnightQuietAction("Reading downloads", { current?.account?.let { offline = OfflineSelection(it) } }, enabled = current?.account != null && !opening)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!history, { history = false }, { Text("My List") }, modifier = Modifier.focusHighlight())
            FilterChip(history, { history = true }, { Text("History") }, modifier = Modifier.focusHighlight())
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { FilterChip(kind == null, { kindName = null }, { Text("All") }, modifier = Modifier.focusHighlight()) }
            items(MediaKind.entries) { option ->
                FilterChip(kind == option, { kindName = option.name }, { Text(option.name.lowercase().replaceFirstChar { it.uppercase() }) },
                    modifier = Modifier.focusHighlight())
            }
        }
        PageSearch(query, { query = it.take(256) }, "Search source library", "Clear source library search")
        MidnightQuietAction(status?.let { "Status: ${sourceLibraryStatusLabel(kind, it)}" } ?: "All statuses", { statusPicker = true })
        if (current == null || opening) LinearProgressIndicator(Modifier.fillMaxWidth())
        (message ?: current?.error)?.let { Text(it); MidnightQuietAction("Retry", { retry++; message = null }, enabled = !opening) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (current?.page != null && entries.isEmpty()) item { Text("No source titles match these filters.") }
            items(entries, key = { "${it.ref.kind}:${it.ref.mediaKey}" }) { row ->
                MidnightSettingRow(row.title, description = "${row.ref.kind.name.lowercase()} · ${sourceLibraryStatusLabel(row.ref.kind, row.status)}",
                    enabled = !opening, onClick = { open(row, false) })
                if (row.unitId != null && row.watchedAt != null) MidnightQuietAction("Continue ${row.title}", { open(row, true) }, enabled = !opening)
            }
            if (cursors.size > 1) item { MidnightQuietAction("Previous page", { cursors = cursors.dropLast(1) }, enabled = !opening) }
            current?.page?.nextOffset?.let { next -> item { MidnightQuietAction("Next page", { cursors = cursors + next }, enabled = !opening) } }
        }
    }
    if (statusPicker) MidnightDialogHost(onDismiss = { statusPicker = false }, header = { Text("Library status") }) {
        MidnightChoiceRow("All statuses", status == null, { status = null; statusPicker = false })
        SOURCE_LIBRARY_STATUSES.forEach { option ->
            MidnightChoiceRow(sourceLibraryStatusLabel(kind, option), status == option, { status = option; statusPicker = false })
        }
    }
}
