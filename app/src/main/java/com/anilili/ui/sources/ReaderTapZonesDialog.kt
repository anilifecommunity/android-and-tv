package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.reading.*
import com.anilili.ui.dialogs.*
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun ReaderTapZonesDialog(preferences: ReaderPreferences, saving: Boolean, failed: Boolean,
    onSave: (String, JsonPrimitive) -> Unit, onClose: () -> Unit) {
    var scroll by remember { mutableStateOf(false) }
    var selected by remember(scroll) { mutableStateOf<Int?>(null) }
    val field = if (scroll) "tapZonesScroll" else "tapZonesPaged"
    val layout = remember(preferences, scroll) { preferences.tapLayout(scroll) }
    val actions = listOf(ReaderTapAction.toggleMenu) +
        (if (scroll) listOf(ReaderTapAction.scrollUp, ReaderTapAction.scrollDown) else listOf(ReaderTapAction.prevPage, ReaderTapAction.nextPage)) +
        listOf(ReaderTapAction.prevChapter, ReaderTapAction.nextChapter, ReaderTapAction.none)
    MidnightPage(onDismiss = onClose) {
        Text("Tap zones", style = MaterialTheme.typography.headlineSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MidnightQuietAction("Paged", { scroll = false }, enabled = !saving && scroll)
            MidnightQuietAction("Scrolling", { scroll = true }, enabled = !saving && !scroll)
        }
        Text(if (scroll) "Used when scrolling text or vertical image pages." else "Used for book pages and horizontal image pages. Right-to-left mirrors page actions only.")
        BoxWithConstraints(Modifier.fillMaxWidth().height(240.dp)) {
            layout.zones.forEachIndexed { index, zone ->
                MidnightQuietAction("${index + 1}", { selected = index }, Modifier
                    .absoluteOffset(x = maxWidth * zone.left.toFloat(), y = maxHeight * zone.top.toFloat())
                    .size(maxWidth * (zone.right - zone.left).toFloat(), maxHeight * (zone.bottom - zone.top).toFloat())
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant), enabled = !saving)
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(layout.zones) { index, zone ->
                MidnightSettingRow("Zone ${index + 1}", value = zone.action.label, enabled = !saving, onClick = { selected = index })
            }
            if (failed) item { MidnightInlineNotice("Tap zones could not be saved. Check available storage and retry.") }
        }
        MidnightQuietAction("Reset this layout", { onSave(field, JsonPrimitive("")) }, enabled = !saving)
        MidnightQuietAction("Close", onClose)
    }
    selected?.takeIf { it in layout.zones.indices }?.let { index ->
        MidnightChoicePicker("Tap zones", "Zone ${index + 1}", actions, layout.zones[index].action,
            { it.label }, { action -> onSave(field, JsonPrimitive(layout.withAction(index, action).encode())) }, onDismiss = { selected = null })
    }
}
