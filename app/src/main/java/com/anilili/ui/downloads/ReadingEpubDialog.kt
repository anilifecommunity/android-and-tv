package com.anilili.ui.downloads

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.model.ReadingDownload
import com.anilili.ui.dialogs.*

@Composable
internal fun ReadingEpubDialog(chapters: List<ReadingDownload>, message: String?, onExport: (Set<String>, Boolean) -> Unit, onClose: () -> Unit) {
    var selected by remember(chapters) { mutableStateOf(emptySet<String>()) }
    var includeNumber by remember { mutableStateOf(true) }
    var from by remember(chapters) { mutableIntStateOf(0) }
    var to by remember(chapters) { mutableIntStateOf(chapters.lastIndex) }
    var endpoint by remember { mutableStateOf<Int?>(null) }
    fun label(index: Int) = chapters.getOrNull(index)?.let { "${index + 1}. ${it.title}" }.orEmpty()
    MidnightPage(onDismiss = { if (endpoint != null) endpoint = null else onClose() }) {
        Text(if (endpoint == 0) "Start chapter" else if (endpoint == 1) "End chapter" else "Export EPUB", style = MaterialTheme.typography.headlineSmall)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp)) {
            if (endpoint == null) item { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Only downloaded chapters from this edition are listed. Undownloaded chapters will not be included.")
                if (message != null) MidnightInlineNotice(message)
                MidnightQuietAction("Select all downloaded", { selected = chapters.map { it.id }.toSet() })
                MidnightQuietAction("Clear selection", { selected = emptySet() })
                MidnightSettingRow("From", value = label(from), onClick = { endpoint = 0 })
                MidnightSettingRow("To", value = label(to), onClick = { endpoint = 1 })
                MidnightQuietAction("Select inclusive range", { selected = chapters.subList(from, to + 1).map { it.id }.toSet() }, enabled = from in chapters.indices && to >= from)
                MidnightSelectionRow("Include chapter numbers in titles", includeNumber, { includeNumber = it })
            } }
            itemsIndexed(chapters, key = { _, chapter -> chapter.id }) { index, chapter ->
                if (endpoint != null) MidnightSettingRow(label(index), enabled = endpoint == 0 || index >= from, onClick = {
                    if (endpoint == 0) { from = index; if (to < from) to = from } else to = index
                    endpoint = null
                }) else MidnightSelectionRow(chapter.title, chapter.id in selected,
                    { checked -> selected = if (checked) selected + chapter.id else selected - chapter.id }, subtitle = chapter.sourceOrdinal)
            }
        }
        if (endpoint == null) MidnightFilledAction("Export ${selected.size} chapters", { onExport(selected, includeNumber) }, enabled = selected.isNotEmpty())
        MidnightQuietAction(if (endpoint != null) "Back to selection" else "Cancel", { if (endpoint != null) endpoint = null else onClose() })
    }
}
