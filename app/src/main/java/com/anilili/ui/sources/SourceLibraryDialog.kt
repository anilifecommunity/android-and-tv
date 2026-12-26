package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import com.anilili.data.AppGraph
import com.anilili.data.extensions.InstalledExtensionSource
import com.anilili.data.extensions.SourceForegroundStatus
import com.anilili.data.library.*
import com.anilili.data.model.MediaKind
import com.anilili.data.model.ReadingDownload
import com.anilili.data.model.READING_DOWNLOAD_KINDS
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.components.PageSearch
import com.anilili.ui.components.LocalAppChromeBottomInset
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

private data class LibraryRequest(val profile: String, val revision: Long, val kind: MediaKind?, val offset: Int,
    val query: String, val status: String?, val hideAdult: Boolean, val history: Boolean, val groupId: String?, val listId: String?,
    val selection: com.anilili.data.settings.ContentSelection?, val order: MovieLibraryOrder, val after: SourceLibraryEntry?)
private class LibraryLoad(val request: LibraryRequest, val account: AccountScope?,
    val page: SourceLibraryPage?, val error: String? = null, val group: SourceGroup? = null, val list: SourceList? = null,
    val moreSorted: Boolean = false)
private class LibrarySelection(val source: InstalledExtensionSource, val saved: SavedSourceItem, val account: AccountScope, val unitId: String?)
private class OfflineSelection(val account: AccountScope, val record: ReadingDownload? = null)
private class LabelSelection(val account: AccountScope, val media: com.anilili.data.model.MediaRef?)
private class LibraryActions(val account: AccountScope, val row: SourceLibraryEntry, val group: SourceGroup?)

@Composable
internal fun SourceLibraryDialog(onDismiss: () -> Unit, onVideoReady: () -> Unit,
    contentSelection: com.anilili.data.settings.ContentSelection? = null, embedded: Boolean = false) {
    val selectedProfile by Profiles.activeId.collectAsState()
    val profile = selectedProfile ?: "default"
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    val hideAdult by SettingsStore.hideAdultContent.collectAsState()
    val language by SettingsStore.menuLanguage.collectAsState()
    var kindName by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var status by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var query by rememberSaveable(profile) { mutableStateOf("") }
    var history by rememberSaveable(profile) { mutableStateOf(false) }
    var groupId by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var listId by rememberSaveable(profile) { mutableStateOf<String?>(null) }
    var groupUnits by rememberSaveable(profile, groupId) { mutableStateOf(false) }
    var cursors by rememberSaveable(profile, kindName, status, query, history, hideAdult, groupId, listId, contentSelection) { mutableStateOf(listOf(0)) }
    val movies = contentSelection?.mode == ContentMode.MOVIE_TV
    var movieOrder by rememberSaveable(profile) { mutableStateOf(MovieLibraryOrder.UPDATED) }
    val order = if (movies && groupId == null && listId == null) movieOrder else MovieLibraryOrder.UPDATED
    val sorted = order != MovieLibraryOrder.UPDATED
    val offset = if (sorted) 0 else cursors.last()
    val kind = MediaKind.entries.firstOrNull { it.name == kindName && (contentSelection == null || it in contentSelection.kinds) }
    val filter = SourceLibraryFilter(kind, query, status, hideAdult, history, contentSelection)
    var anchors by remember(profile, filter, order, revision) { mutableStateOf(emptyList<SourceLibraryEntry>()) }
    val statusKind = kind ?: contentSelection?.kinds?.firstOrNull()
    var retry by remember(profile) { mutableIntStateOf(0) }
    var opening by remember(profile) { mutableStateOf(false) }
    var message by remember(profile) { mutableStateOf<String?>(null) }
    var selected by remember(profile) { mutableStateOf<LibrarySelection?>(null) }
    var offline by remember(profile) { mutableStateOf<OfflineSelection?>(null) }
    var groups by remember(profile) { mutableStateOf<LabelSelection?>(null) }
    var lists by remember(profile) { mutableStateOf<LabelSelection?>(null) }
    var actions by remember(profile) { mutableStateOf<LibraryActions?>(null) }
    var statusPicker by remember { mutableStateOf(false) }
    LaunchedEffect(revision, hideAdult) { actions = null }
    groups?.let { selection ->
        key(selection.account, selection.media) {
            SourceGroupsDialog(selection.account, groupId, selection.media, onChoose = { chosen ->
                if (selection.media == null) { groupId = chosen; listId = null }
                groups = null
            }, onDismiss = { groups = null })
        }
        return
    }
    lists?.let { selection ->
        key(selection.account, selection.media) {
            SourceListsDialog(selection.account, listId, selection.media, filter = filter, onChoose = { chosen ->
                if (selection.media == null) { listId = chosen; groupId = null }
                lists = null
            }, onDismiss = { lists = null })
        }
        return
    }
    offline?.let { selection ->
        key(selection.account, selection.record?.id) {
            com.anilili.ui.downloads.ReadingDownloadsScreen({ offline = null }, initialDownload = selection.record, initialAccount = selection.account)
        }
        return
    }
    selected?.let { selection ->
        key(selection.source.ownerKey, selection.source.lifecycle, selection.saved.item.ref.target, selection.account, selection.unitId) {
            SourceBrowseDialog(selection.source, { selected = null }, onVideoReady = onVideoReady, initialItem = selection.saved.item,
                initialAccount = selection.account, initialUnitId = selection.unitId, selection = contentSelection, reconnectSaved = selection.saved)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val request = LibraryRequest(profile, revision, kind, offset, query, status, hideAdult, history, groupId, listId, contentSelection, order, anchors.lastOrNull())
    val load by produceState<LibraryLoad?>(null, request, retry) {
        try {
            val account = AppGraph.mediaDatabase.accountScope(profile)
            AppGraph.requireReadingAccount(account)
            val group = groupId?.let { requireNotNull(AppGraph.sourceGroups.get(account, it)) }
            val list = listId?.let { requireNotNull(AppGraph.sourceLists.get(account, it)) }
            if (list != null && !list.supports(filter)) { listId = null; return@produceState }
            suspend fun readPage(cursor: Int) = AppGraph.sourceLibrary.page(account, request.kind, cursor,
                hideAdult = request.hideAdult, query = request.query, status = request.status, history = request.history,
                groupId = request.groupId, listId = request.listId, selection = request.selection)
            if (sorted) {
                if (request.query.isNotBlank()) delay(200)
                val window = withContext(Dispatchers.Default) {
                    sortedMovieLibraryWindow(order, request.after, read = ::readPage)
                }
                AppGraph.requireReadingAccount(account)
                value = LibraryLoad(request, account, window.page, moreSorted = window.more)
                return@produceState
            }
            var cursor = offset
            var page: SourceLibraryPage
            do {
                page = readPage(cursor)
                cursor = page.nextOffset ?: cursor
                yield()
            } while (page.entries.isEmpty() && page.nextOffset != null)
            AppGraph.requireReadingAccount(account)
            value = LibraryLoad(request, account, page, group = group, list = list)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { value = LibraryLoad(request, null, null, "The source library could not be loaded. Check available storage and retry.") }
    }
    val current = load?.takeIf { it.request == request }
    val entries = current?.page?.entries.orEmpty().filter { !hideAdult || it.isAdult == false }
    val configuration by SettingsStore.extensionConfigurationRevision.collectAsState()
    val registry by AppGraph.sourceRegistry.changes.collectAsState()
    val preferDub by SettingsStore.preferDub.collectAsState()
    var active by remember(profile, groupId) { mutableStateOf(false) }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    DisposableEffect(lifecycle, profile, groupId, groupUnits) {
        var window: AutoCloseable? = null
        fun start() { if (groupUnits && groupId != null && window == null) window = SourceForegroundStatus.enter(); active = true }
        fun stop() { active = false; window?.close(); window = null }
        val observer = LifecycleEventObserver { _, event -> when (event) {
            Lifecycle.Event.ON_START -> start()
            Lifecycle.Event.ON_STOP -> stop()
            else -> Unit
        } }
        lifecycle?.addObserver(observer)
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) start()
        onDispose { lifecycle?.removeObserver(observer); stop() }
    }
    val groupCache = remember(current?.account, groupId, revision, configuration, registry, hideAdult, preferDub, active) {
        SourceGroupUnitCache { ref -> sourceGroupUnitRows(checkNotNull(current?.account), ref, preferDub, hideAdult) }
    }
    fun groupWrite(account: AccountScope, operation: suspend () -> Unit) {
        if (opening) return
        opening = true; message = null
        scope.launch {
            try { AppGraph.requireReadingAccount(account); operation(); AppGraph.requireReadingAccount(account); actions = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "The group change could not be saved. Check your profile and storage, then retry." }
            finally { opening = false }
        }
    }
    fun open(row: SourceLibraryEntry, resume: Boolean, unitId: String? = null) {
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
                if (saved == null) {
                    val installed = AppGraph.sourceSessions.installedSources(account.profileId).filter { sourceLibrarySourceMatches(it, row.ref) }.singleOrNull()
                    AppGraph.requireReadingAccount(account)
                    if (installed == null) message = "Install the original source to reconnect this title on this device."
                    else {
                        val candidate = AppGraph.sourceLibrary.reconnectCandidate(account, installed, row.ref)
                        AppGraph.requireReadingAccount(account)
                        if (candidate == null) message = "This saved title changed. Reopen My List and try again."
                        else selected = LibrarySelection(installed, candidate, account, if (resume) candidate.unitId else unitId)
                    }
                }
                else {
                    val installed = AppGraph.sourceSessions.installedSources(account.profileId).firstOrNull { it.ownerKey == saved.ownerKey && it.active }
                    AppGraph.requireReadingAccount(account)
                    if (installed == null) message = "The saved source is not installed. Return to Sources to restore it."
                    else selected = LibrarySelection(installed, saved, account, if (resume) saved.unitId else unitId)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "This title could not be opened. Review its original source and settings, then retry." }
            finally { opening = false }
        }
    }
    val dismiss = { if (!opening) onDismiss() }
    val controls: @Composable () -> Unit = {
        Text(current?.group?.name ?: current?.list?.name ?: contentSelection?.mode?.label(language)?.let { "$it library" } ?: "Source library", style = MaterialTheme.typography.headlineSmall)
        if (!movies) Text("Titles saved from installed sources.")
        contentSelection?.comicFormat?.let { Text("Format: ${it.label()}") }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { MidnightQuietAction("Series groups", { current?.account?.let { groups = LabelSelection(it, null) } }, enabled = current?.account != null && !opening) }
            item { MidnightQuietAction("Custom lists", { current?.account?.let { lists = LabelSelection(it, null) } }, enabled = current?.account != null && !opening) }
            if (!movies) item { MidnightQuietAction("Reading downloads", { current?.account?.let { offline = OfflineSelection(it) } }, enabled = current?.account != null && !opening) }
        }
        if (groupId != null || listId != null) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { MidnightQuietAction("All source titles", { groupId = null; listId = null }, enabled = !opening) }
            current?.group?.let { group -> current?.account?.let { account ->
                item { MidnightQuietAction("Use automatic group cover", { groupWrite(account) { AppGraph.sourceGroups.cover(account, group.id, null) } }, enabled = !opening) }
            } }
        }
        if (movies && groupId == null && listId == null) {
            MovieLibraryTabs(history, status) { showHistory, chosen ->
                history = showHistory
                status = chosen
            }
        } else if (groupId == null && listId == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!history, { history = false }, { Text("My List") }, modifier = Modifier.focusHighlight())
            FilterChip(history, { history = true }, { Text("History") }, modifier = Modifier.focusHighlight())
        }
        else if (groupId != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!groupUnits, { groupUnits = false }, { Text("Titles") }, modifier = Modifier.focusHighlight())
            FilterChip(groupUnits, { groupUnits = true }, { Text(if (movies) "Episodes" else "Episodes / chapters") }, modifier = Modifier.focusHighlight())
        }
        if (!movies || contentSelection?.streamingKind == null) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { FilterChip(kind == null, { kindName = null }, { Text("All") }, modifier = Modifier.focusHighlight()) }
            items(MediaKind.entries.filter { contentSelection == null || it in contentSelection.kinds }) { option ->
                FilterChip(kind == option, { kindName = option.name }, { Text(if (!movies) option.name.lowercase().replaceFirstChar { it.uppercase() }
                    else if (option == MediaKind.TV) "TV series" else "Movies") },
                    modifier = Modifier.focusHighlight())
            }
        }
        PageSearch(query, { query = it.take(256) }, if (movies) "Search your titles" else "Search source library", "Clear source library search")
        val statusLabel = status?.let { "Status: ${sourceLibraryStatusLabel(statusKind, it)}" } ?: "All statuses"
        if (movies && groupId == null && listId == null) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item { MidnightQuietAction(statusLabel, { statusPicker = true }) }
                item { MovieLibrarySort(order) { movieOrder = it; cursors = listOf(0) } }
            }
        } else MidnightQuietAction(statusLabel, { statusPicker = true })
    }
    val content: @Composable ColumnScope.() -> Unit = {
        if (!movies) controls()
        if (current == null || opening) LinearProgressIndicator(Modifier.fillMaxWidth())
        (message ?: current?.error)?.let { Text(it); MidnightQuietAction("Retry", { retry++; message = null }, enabled = !opening) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (movies) item(key = "movie-library-controls") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { controls() }
            }
            if (!groupUnits) current?.group?.let { group -> current?.account?.let { account ->
                item(key = "group-cover:${group.id}") { SourceGroupCover(account, group) }
            } }
            if (current?.page != null && entries.isEmpty()) item {
                when {
                    !movies -> Text("No source titles match these filters.")
                    query.isNotEmpty() || status != null || kind != null -> {
                        Text("No titles match these filters.")
                        MidnightQuietAction("Clear filters", { query = ""; status = null; kindName = null })
                    }
                    groupId != null || listId != null -> Text("No matching movies or series in this collection.")
                    history -> Text("Movies and episodes you play will appear here.")
                    else -> Text("Open a movie or series and choose Save to My List to add it here.")
                }
            }
            if (groupId != null && groupUnits) {
                if (active) sourceGroupUnits(entries, groupCache, !opening) { member, unit -> open(member, false, unit) }
            } else items(entries, key = { "${it.ref.kind}:${it.ref.mediaKey}" }) { row ->
                val cover = current?.group?.coverAssetId == sourceGroupCoverId(row.ref)
                if (movies && current?.account != null) {
                    MovieLibraryRow(row, current.account, revision, cover, !opening,
                        onOpen = { open(row, false) }, onResume = { open(row, true) },
                        onOptions = { actions = LibraryActions(current.account, row, current.group) })
                    return@items
                }
                MidnightSettingRow(row.title, description = "${row.ref.kind.name.lowercase()} · ${sourceLibraryStatusLabel(row.ref.kind, row.status)}" + if (cover) " · Group cover" else "",
                    enabled = !opening, onClick = { open(row, false) })
                if (row.unitId != null && row.watchedAt != null) MidnightQuietAction("Continue ${row.title}", { open(row, true) }, enabled = !opening)
                MidnightQuietAction("Options for ${row.title}", { current?.account?.let { actions = LibraryActions(it, row, current?.group) } }, enabled = !opening)
            }
            if (sorted && anchors.isNotEmpty()) item {
                MidnightQuietAction("Previous page", { anchors = anchors.dropLast(1) }, enabled = !opening)
            }
            if (current?.moreSorted == true && entries.isNotEmpty()) item {
                MidnightQuietAction("Next page", { anchors = anchors + entries.last() }, enabled = !opening)
            }
            if (!sorted && cursors.size > 1) item { MidnightQuietAction("Previous page", { cursors = cursors.dropLast(1) }, enabled = !opening) }
            current?.page?.nextOffset?.let { next -> item { MidnightQuietAction("Next page", { cursors = cursors + next }, enabled = !opening) } }
        }
    }
    if (embedded) {
        BackHandler(onBack = dismiss)
        Column(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 16.dp,
            bottom = LocalAppChromeBottomInset.current + 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    } else MidnightPage(onDismiss = dismiss, content = content)
    if (statusPicker) MidnightDialogHost(onDismiss = { statusPicker = false }, header = { Text("Library status") }) {
        MidnightChoiceRow("All statuses", status == null, { status = null; statusPicker = false })
        SOURCE_LIBRARY_STATUSES.forEach { option ->
            MidnightChoiceRow(sourceLibraryStatusLabel(statusKind, option), status == option, { status = option; statusPicker = false })
        }
    }
    actions?.takeIf { !hideAdult || it.row.isAdult == false }?.let { action ->
        val group = action.group
        val index = action.row.groupIndex
        MidnightDialogHost(onDismiss = { if (!opening) actions = null }, canDismiss = !opening, header = { Text(action.row.title) }) {
            MidnightQuietAction("Choose series group", { groups = LabelSelection(action.account, action.row.ref); actions = null }, enabled = !opening)
            MidnightQuietAction("Choose custom lists", { lists = LabelSelection(action.account, action.row.ref); actions = null }, enabled = !opening)
            if (group != null && index != null) {
                MidnightQuietAction("Move earlier", { groupWrite(action.account) { AppGraph.sourceGroups.moveMember(action.account, group.id, action.row.ref, index - 1) } }, enabled = !opening && index > 0)
                MidnightQuietAction("Move later", { groupWrite(action.account) { AppGraph.sourceGroups.moveMember(action.account, group.id, action.row.ref, index + 1) } }, enabled = !opening)
                MidnightQuietAction("Use as group cover", { groupWrite(action.account) { AppGraph.sourceGroups.cover(action.account, group.id, action.row.ref) } }, enabled = !opening)
            }
            message?.let { Text(it) }
        }
    }
}
