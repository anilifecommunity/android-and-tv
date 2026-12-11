package com.anilili.ui.sources

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.reading.NovelDocument
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

@Composable
internal fun SourceNovelReader(reader: SourceNovelReaderState, busy: Boolean, message: String?,
    onPosition: (SourceMediaUnit, Int, Int) -> Unit, onRead: (SourceMediaUnit, Boolean) -> Unit, onClose: () -> Unit) {
    MidnightPage(onDismiss = onClose) {
        Text(reader.unit.title, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (reader.chapterLabel.isNotEmpty()) Text(reader.chapterLabel, style = MaterialTheme.typography.labelLarge)
        if (reader.preview) MidnightInlineNotice("Preview: reading progress is not saved.")
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val document = reader.document
        if (document != null && document.hasContent) {
            key(document, reader.unit) {
                NovelTextViewport(document, reader.offset, Modifier.weight(1f).fillMaxWidth()) { offset, permille ->
                    onPosition(reader.unit, offset, permille)
                }
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (!busy && document != null) Text("This chapter contains no readable text.")
            }
        }
        message?.let { MidnightInlineNotice(it) }
        if (!busy && document == null) MidnightQuietAction("Retry chapter", { onRead(reader.unit, reader.preview) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MidnightQuietAction("Previous", { reader.previous?.let { onRead(it, reader.preview) } }, Modifier.weight(1f), enabled = !busy && reader.previous != null && reader.previous.unavailable == null)
            MidnightQuietAction("Next", { reader.next?.let { onRead(it, reader.preview) } }, Modifier.weight(1f), enabled = !busy && reader.next != null && reader.next.unavailable == null)
        }
        MidnightFilledAction("Back to chapters", onClose)
    }
}

@Composable
private fun NovelTextViewport(document: NovelDocument, restoredOffset: Int, modifier: Modifier, onPosition: (Int, Int) -> Unit) {
    val list = rememberLazyListState()
    val layouts = remember { mutableMapOf<Int, TextLayoutResult>() }
    var layoutRevision by remember { mutableIntStateOf(0) }
    var restored by remember { mutableStateOf(false) }
    var userMoved by remember { mutableStateOf(false) }
    val currentPosition by rememberUpdatedState(onPosition)
    val focus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { if (it is DragInteraction.Start) userMoved = true }
    }
    LaunchedEffect(document, restoredOffset) {
        val index = document.blockAt(restoredOffset) ?: return@LaunchedEffect
        if (!userMoved) {
            list.scrollToItem(index)
            val layout = withTimeoutOrNull(3000) {
                snapshotFlow { layoutRevision }.first { layouts[index] != null }
                layouts[index]
            }
            if (layout != null && !userMoved) {
                val within = (restoredOffset - document.blocks[index].start).coerceIn(0, document.blocks[index].text.length)
                val line = layout.getLineForOffset(within)
                list.scrollToItem(index, layout.getLineTop(line).roundToInt().coerceAtLeast(0))
            }
        }
        restored = true
        if (!userMoved) focus.requestFocus()
    }
    LaunchedEffect(document) {
        snapshotFlow { Triple(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset, layoutRevision) to restored }.collect { (position, ready) ->
            if (ready && list.layoutInfo.visibleItemsInfo.isNotEmpty()) {
                val index = position.first.coerceIn(document.blocks.indices)
                val block = document.blocks[index]
                val layout = layouts[index]
                val offset = block.start + (layout?.let { it.getLineStart(it.getLineForVerticalPosition(position.second.toFloat())) } ?: 0)
                currentPosition(offset, document.permille(offset, atEnd = !list.canScrollForward))
            }
        }
    }
    LazyColumn(modifier.focusRequester(focus).focusHighlight().focusable().onPreviewKeyEvent { event ->
        val direction = when (event.key) { Key.DirectionDown, Key.PageDown -> 1; Key.DirectionUp, Key.PageUp -> -1; else -> 0 }
        if (event.type == KeyEventType.KeyDown && direction != 0 && (if (direction > 0) list.canScrollForward else list.canScrollBackward)) {
            userMoved = true
            scope.launch { list.scrollBy(direction * (list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset) * 0.75f) }
            true
        } else false
    }, state = list, contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp)) {
        itemsIndexed(document.blocks, key = { _, block -> block.start }) { index, block ->
            DisposableEffect(index) { onDispose { layouts.remove(index) } }
            val style = MaterialTheme.typography.bodyLarge
            Text(block.text, style = style.copy(lineHeight = style.fontSize * 1.6f), onTextLayout = {
                layouts[index] = it; layoutRevision++
            })
        }
    }
}
