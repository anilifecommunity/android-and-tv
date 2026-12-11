package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.profiles.Profiles
import com.anilili.data.reading.*
import com.anilili.ui.components.PageSearch
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*

@Composable
internal fun ReadingDownloadDialog(owner: String, chapters: List<SourceMediaUnit>, onQueue: (List<SourceMediaUnit>) -> Unit, onClose: () -> Unit) {
    val profile by Profiles.activeId.collectAsState()
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    var all by remember(chapters) { mutableStateOf<ReadingDownloadSelection?>(null) }
    var failed by remember(chapters) { mutableStateOf(false) }
    var selected by remember(chapters) { mutableStateOf(emptySet<String>()) }
    var query by remember { mutableStateOf("") }
    var group by remember { mutableStateOf<String?>(null) }
    var groupPicker by remember { mutableStateOf(false) }
    var endpoint by remember { mutableStateOf<Int?>(null) }
    var from by remember { mutableIntStateOf(0) }
    var to by remember { mutableIntStateOf((chapters.size - 1).coerceAtLeast(0)) }
    var filtered by remember { mutableStateOf<List<Int>>(emptyList()) }
    var groupRows by remember { mutableStateOf<List<Int>>(emptyList()) }
    var ids by remember(chapters) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(owner, chapters) {
        try { ids = withContext(Dispatchers.Default) { chapters.map { readingDownloadId(owner, it) } } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }
    val identity = ids
    LaunchedEffect(identity, revision, profile) {
        val keys = identity ?: return@LaunchedEffect
        if (chapters.any { it.profileId != (profile ?: "default") }) { onClose(); return@LaunchedEffect }
        try {
            val account = AppGraph.mediaDatabase.accountScope(profile ?: "default")
            val existing = AppGraph.readingDownloads.getMany(account, keys)
            if (Profiles.activeId.value != profile) return@LaunchedEffect
            val blocked = withContext(Dispatchers.Default) { existing.filterValues { it.isActive || it.status == com.anilili.data.model.ReadingDownloadStatus.DONE }.keys.toSet() }
            if (all?.unavailable != blocked || all?.ids != keys) all = ReadingDownloadSelection(chapters, keys, blocked)
            failed = false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true; all = null }
    }
    LaunchedEffect(chapters, query, group) {
        val (rows, shown) = withContext(Dispatchers.Default) {
            val search = query.trim()
            val rows = chapters.indices.filter { group == null || chapters[it].scanlatorLabel.orEmpty().trim() == group }
            rows to rows.filter { index ->
                val chapter = chapters[index]
                search.isEmpty() || listOfNotNull(chapter.title, chapter.ordinal, chapter.scanlatorLabel).any { it.contains(search, ignoreCase = true) }
            }
        }
        groupRows = rows; filtered = shown
    }
    val groups = remember(chapters) { chapters.map { it.scanlatorLabel.orEmpty().trim() }.distinct() }
    val full = all
    var visible by remember { mutableStateOf<ReadingDownloadSelection?>(null) }
    var shown by remember { mutableStateOf<ReadingDownloadSelection?>(null) }
    var chosen by remember { mutableStateOf<List<SourceMediaUnit>>(emptyList()) }
    var computing by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(full, filtered, groupRows) {
        visible = null; shown = null
        if (full != null) {
            val values = withContext(Dispatchers.Default) {
                ReadingDownloadSelection(groupRows.map { chapters[it] }, groupRows.map { full.ids[it] }, full.unavailable) to
                    ReadingDownloadSelection(filtered.map { chapters[it] }, filtered.map { full.ids[it] }, full.unavailable)
            }
            visible = values.first; shown = values.second
        }
    }
    LaunchedEffect(full, selected) {
        computing = true
        chosen = withContext(Dispatchers.Default) { full?.chosen(selected).orEmpty() }
        computing = false
    }
    LaunchedEffect(groupRows) {
        if (from !in groupRows) from = groupRows.firstOrNull() ?: 0
        if (to !in groupRows || to < from) to = groupRows.lastOrNull() ?: from
    }
    fun label(index: Int) = chapters.getOrNull(index)?.let { listOfNotNull(it.ordinal, it.title, it.scanlatorLabel).distinct().joinToString(" · ") }.orEmpty()
    fun applyRange() {
        if (full == null) return
        val start = groupRows.indexOf(from); val end = groupRows.indexOf(to)
        if (start >= 0 && end >= start) selected = visible?.replaceRange(selected, start, end) ?: selected
    }
    MidnightPage(onDismiss = { if (endpoint != null) endpoint = null else onClose() }) {
        Text(if (endpoint == 0) "Start chapter" else if (endpoint == 1) "End chapter" else "Download chapters", style = MaterialTheme.typography.headlineSmall)
        PageSearch(query, { query = it.take(512) }, "Find a chapter or group", "Clear chapter search")
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
        if (endpoint == null) item { Column {
            MidnightSettingRow("Scanlator group", value = group?.ifEmpty { "Ungrouped" } ?: "All groups", onClick = { groupPicker = true })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MidnightQuietAction("All shown", { selected = selected + shown?.availableIds().orEmpty() }, enabled = shown?.chapters?.isNotEmpty() == true && !submitting)
                MidnightQuietAction("First 10 shown", { selected = selected + shown?.nextIds(0, 10).orEmpty() }, enabled = shown?.chapters?.isNotEmpty() == true && !submitting)
            }
            MidnightQuietAction("Clear selection", { selected = emptySet() }, enabled = !submitting)
            MidnightSettingRow("From", value = label(from), onClick = { endpoint = 0 })
            MidnightSettingRow("To", value = label(to), onClick = { endpoint = 1 })
            MidnightQuietAction("Select inclusive range", ::applyRange, enabled = visible != null && groupRows.indexOf(from) >= 0 && groupRows.indexOf(to) >= groupRows.indexOf(from))
        } }
            if (full == null && !failed) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (failed) item { MidnightInlineNotice("Chapter download choices could not be loaded. Close this window, check the active profile and try again.") }
            if (full != null && filtered.isEmpty()) item { Text("No chapters match this search and group.") }
            items(filtered, key = { chapters[it].unitId }) { index ->
                val chapter = chapters[index]
                val id = full?.ids?.get(index)
                val available = full != null && id != null && id !in full.unavailable && chapter.unavailable == null
                if (endpoint != null) {
                    val allowed = endpoint == 0 || index >= from
                    MidnightSettingRow(label(index), enabled = allowed, onClick = {
                        if (endpoint == 0) { from = index; if (to < from) to = from } else to = index
                        endpoint = null
                    })
                } else MidnightSelectionRow(chapter.title, selected = id != null && id in selected,
                    onSelectedChange = { checked -> if (id != null) selected = if (checked) selected + id else selected - id },
                    subtitle = listOfNotNull(chapter.ordinal, chapter.scanlatorLabel, chapter.unavailable).joinToString(" · "),
                    trailing = if (!available && chapter.unavailable == null) "Saved or queued" else null, enabled = available && !submitting)
            }
        }
        if (endpoint == null) {
            MidnightFilledAction("Queue ${chosen.size} chapters", {
                val snapshot = selected
                submitting = true
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.Default) { full?.chosen(snapshot).orEmpty() }
                        if (result.isNotEmpty()) onQueue(result)
                        onClose()
                    } finally { submitting = false }
                }
            }, enabled = !computing && !submitting && chosen.isNotEmpty())
        }
        MidnightQuietAction(if (endpoint != null) "Back" else "Close", { if (endpoint != null) endpoint = null else onClose() })
    }
    if (groupPicker) MidnightChoicePicker("Reading", "Scanlator group", listOf<String?>(null) + groups, group,
        label = { it?.ifEmpty { "Ungrouped" } ?: "All groups" }, onSelect = { group = it; groupPicker = false }, onDismiss = { groupPicker = false })
}
