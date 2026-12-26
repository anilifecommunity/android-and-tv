package com.anilili.ui.sources

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.library.SourceLibraryEntry
import com.anilili.data.model.MediaKind
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.VideoPosition
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import java.text.DateFormat
import java.util.Date

@Composable
internal fun MovieLibraryTabs(
    history: Boolean,
    status: String?,
    onTab: (history: Boolean, status: String?) -> Unit,
) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            FilterChip(!history && status != "PLANNING" && status != "CURRENT",
                { onTab(false, null) }, { Text("My List") }, modifier = Modifier.focusHighlight())
        }
        items(listOf("PLANNING", "CURRENT")) { choice ->
            FilterChip(!history && status == choice, { onTab(false, choice) },
                { Text(sourceLibraryStatusLabel(MediaKind.MOVIE, choice)) }, modifier = Modifier.focusHighlight())
        }
        item {
            FilterChip(history, { onTab(true, null) }, { Text("History") }, modifier = Modifier.focusHighlight())
        }
    }
}

@Composable
internal fun MovieLibrarySort(order: MovieLibraryOrder, onOrder: (MovieLibraryOrder) -> Unit) {
    var sorting by remember { mutableStateOf(false) }
    MidnightQuietAction("Sort · ${order.label}", { sorting = true })
    if (sorting) MidnightDialogHost(onDismiss = { sorting = false }, header = { Text("Sort titles") }) {
        MovieLibraryOrder.entries.forEach { option ->
            MidnightChoiceRow(option.label, option == order, { onOrder(option); sorting = false })
        }
    }
}

@Composable
internal fun MovieLibraryRow(
    row: SourceLibraryEntry,
    account: AccountScope,
    revision: Long,
    cover: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onResume: () -> Unit,
    onOptions: () -> Unit,
) {
    val watched = remember(row.watchedAt) {
        row.watchedAt?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
    }
    val description = listOfNotNull(
        if (row.ref.kind == MediaKind.TV) "TV series" else "Movie",
        row.status?.let { sourceLibraryStatusLabel(row.ref.kind, it) },
        watched?.let { "Last played $it" },
        if (cover) "Group cover" else null,
    ).joinToString(" · ")
    Column(Modifier.fillMaxWidth()) {
        MidnightSettingRow(row.title, description = description, enabled = enabled, onClick = onOpen)
        if (row.unitId != null && row.watchedAt != null) {
            // Only visible rows need a position. A missing progress record still permits opening
            // the exact unit through the normal source and account checks.
            val position by key(account, revision, row.ref, row.unitId) {
                produceState<VideoPosition?>(null) {
                    try {
                        AppGraph.requireReadingAccount(account)
                        val saved = AppGraph.videoProgress.get(account, row.ref, row.unitId)
                        AppGraph.requireReadingAccount(account)
                        value = saved
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { value = null }
                }
            }
            position?.takeIf { !it.completed && it.durationMs > 0 && it.positionMs > 0 }?.let { saved ->
                LinearProgressIndicator(
                    progress = { (saved.positionMs.toFloat() / saved.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            MidnightQuietAction(movieLibraryPlayLabel(row.ref.kind, position), onResume, enabled = enabled)
        }
        MidnightQuietAction("Options for ${row.title}", onOptions, enabled = enabled)
    }
}
