package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.ui.dialogs.*

@Composable
internal fun ReaderChapterPicker(chapters: List<SourceMediaUnit>, current: SourceMediaUnit,
    onSelect: (SourceMediaUnit) -> Unit, onClose: () -> Unit, title: String = "Chapters") {
    if (current.isMovieOrTv) {
        MoviePlayerPicker(chapters, current, onSelect, onClose)
        return
    }
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = maxOf(0, chapters.indexOf(current) - 2))
    MidnightPage(onDismiss = onClose) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, contentPadding = PaddingValues(vertical = 12.dp)) {
            items(chapters, key = { it.unitId }) { chapter ->
                MidnightSettingRow(chapter.title, value = if (chapter === current) "Current" else null,
                    description = listOfNotNull(chapter.season?.takeIf { chapter.media.kind in setOf(com.anilili.data.model.MediaKind.ANIME, com.anilili.data.model.MediaKind.TV) }?.let { "Season $it" },
                        chapter.ordinal, chapter.scanlatorLabel, chapter.unavailable).distinct().joinToString(" · ").ifEmpty { null },
                    enabled = chapter.unavailable == null, onClick = { if (chapter === current) onClose() else onSelect(chapter) })
            }
        }
        MidnightQuietAction("Close", onClose)
    }
}

@Composable
internal fun ReaderUnsavedExit(enabled: Boolean, onRetry: () -> Unit, onLeave: () -> Unit) {
    val focus = remember { FocusRequester() }
    Text("Your latest position may be lost if the app closes before it can be saved.", style = MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MidnightQuietAction("Retry save", onRetry, Modifier.focusRequester(focus), enabled = enabled)
        MidnightQuietAction("Return without saving", onLeave, enabled = enabled)
    }
    LaunchedEffect(enabled) { if (enabled) focus.requestFocus() }
}
