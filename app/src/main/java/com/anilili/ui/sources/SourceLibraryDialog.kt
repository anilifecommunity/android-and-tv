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
    val query: String, val status: String?, val hideAdult: Boolean)
private class LibraryLoad(val request: LibraryRequest, val account: AccountScope?,
    val page: SourceLibraryPage?, val error: String? = null)

@Composable
internal fun SourceLibraryDialog(onDismiss: () -> Unit, onVideoReady: () -> Unit) {
    val selectedProfile by Profiles.activeId.collectAsState()
    val profile = selectedProfile ?: "default"
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    val hideAdult by SettingsStore.hideAdultContent.collectAsState()
    var kindName by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var status by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var query by rememberSaveable(profile) { mutableStateOf("") }
    var cursors by rememberSaveable(profile, kindName, status, query) { mutableStateOf(listOf(0)) }
    val offset = cursors.last()
    val kind = MediaKind.entries.firstOrNull { it.name == kindName }
    var retry by remember(profile) { mutableIntStateOf(0) }
    var opening by remember(profile) { mutableStateOf(false) }
    var message by remember(profile) { mutableStateOf<String?>(null) }
    var selected by remember(profile) { mutableStateOf<Triple<InstalledExtensionSource, SavedSourceItem, AccountScope>?>(null) }
    var statusPicker by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val request = LibraryRequest(profile, revision, kind, offset, query, status, hideAdult)
    val load by produceState<LibraryLoad?>(null, request, retry) {
        try {
            val account = AppGraph.mediaDatabase.accountScope(profile)
            AppGraph.requireReadingAccount(account)
            var cursor = offset
            var page: SourceLibraryPage
            do {
                page = AppGraph.sourceLibrary.page(account, kind, cursor, hideAdult = hideAdult, query = query, status = status)
                cursor = page.nextOffset ?: cursor
                yield()
            } while (page.entries.isEmpty() && page.nextOffset != null)
            AppGraph.requireReadingAccount(account)
            value = LibraryLoad(request, account, page)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { value = LibraryLoad(request, null, null, "The source library could not be loaded. Check available storage and retry.") }
    }
    val current = load?.takeIf { it.request == request }
    LaunchedEffect(current?.account) {
        val account = current?.account
        if (account != null && selected?.third?.let { it != account } == true) selected = null
    }
    val entries = current?.page?.entries.orEmpty().filter { !hideAdult || it.isAdult == false }
    val dismiss = { if (!opening) onDismiss() }
    MidnightPage(onDismiss = dismiss) {
        Text("Source library", style = MaterialTheme.typography.headlineSmall)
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
            if (current?.page != null && entries.isEmpty()) item { Text("No saved source titles match these filters.") }
            items(entries, key = { "${it.ref.kind}:${it.ref.mediaKey}" }) { row ->
                MidnightSettingRow(row.title, description = "${row.ref.kind.name.lowercase()} · ${sourceLibraryStatusLabel(row.ref.kind, row.status)}",
                    enabled = !opening, onClick = {
                        val account = current?.account
                        if (account != null) {
                            opening = true; message = null
                            scope.launch {
                                try {
                                    AppGraph.requireReadingAccount(account)
                                    val saved = AppGraph.sourceLibrary.open(account, row.ref)
                                    if (saved == null) message = "Reconnect this title from its original source on this device."
                                    else {
                                        val installed = AppGraph.sourceRegistry.installedSources().firstOrNull { it.ownerKey == saved.ownerKey && it.active }
                                        AppGraph.requireReadingAccount(account)
                                        if (installed == null) message = "The saved source is not installed. Return to Sources to restore it."
                                        else selected = Triple(installed, saved, account)
                                    }
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { message = "This title could not be opened. Review its original source and settings, then retry." }
                                finally { opening = false }
                            }
                        }
                    })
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
    selected?.let { (source, saved, account) -> key(source.ownerKey, source.lifecycle, saved.item.ref.target, account) {
        SourceBrowseDialog(source, { selected = null }, onVideoReady = onVideoReady, initialItem = saved.item, initialAccount = account)
    } }
}
