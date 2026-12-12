package com.anilili.ui.sources

import androidx.compose.foundation.focusable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.AppGraph
import com.anilili.data.reading.*
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

@Composable
internal fun SourceNovelReader(reader: SourceNovelReaderState, chapters: List<SourceMediaUnit>, busy: Boolean, message: String?,
    onPosition: (SourceMediaUnit, Int, Int, String?) -> Unit, onRead: (SourceMediaUnit, Boolean) -> Unit, onClose: () -> Unit,
    onRetrySave: () -> Unit, onLeaveUnsaved: (() -> Unit)?) {
    var preferencesAttempt by remember(reader) { mutableIntStateOf(0) }
    var settingsOpen by remember(reader) { mutableStateOf(false) }
    var controlsVisible by remember(reader) { mutableStateOf(true) }
    var chaptersOpen by remember(reader) { mutableStateOf(false) }
    var currentOffset by remember(reader) { mutableIntStateOf(reader.offset) }
    var currentImageAnchor by remember(reader) { mutableStateOf(reader.imageAnchor) }
    var positionKnown by remember(reader) { mutableStateOf(reader.hasSavedPosition) }
    val autoScroll = remember(reader) { mutableStateOf(false) }
    val (settings, settingsFailed) = readerPreferencesState(reader.unit, preferencesAttempt)
    val preferences = settings?.effective
    fun tapAction(action: ReaderTapAction) {
        if (busy || settingsOpen || chaptersOpen || message != null) return
        when (action) {
            ReaderTapAction.toggleMenu -> controlsVisible = !controlsVisible
            ReaderTapAction.prevChapter -> reader.previous?.takeIf { it.unavailable == null }?.let { onRead(it, reader.preview) }
            ReaderTapAction.nextChapter -> reader.next?.takeIf { it.unavailable == null }?.let { onRead(it, reader.preview) }
            else -> Unit
        }
    }
    MidnightPage(onDismiss = onClose) {
        com.anilili.ui.components.IncognitoNotice()
        if (preferences != null) ReaderComfort(preferences)
        if (controlsVisible) {
            Text(reader.unit.title, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (reader.chapterLabel.isNotEmpty()) Text(reader.chapterLabel, style = MaterialTheme.typography.labelLarge)
        } else MidnightQuietAction("Show controls", { controlsVisible = true })
        if (reader.preview) MidnightInlineNotice("Preview: reading progress is not saved.")
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val document = reader.document
        if (preferences == null) {
            if (settingsFailed) {
                MidnightInlineNotice("Reader settings could not be loaded.")
                MidnightQuietAction("Retry settings", { preferencesAttempt++ })
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.weight(1f))
        } else if (document != null && document.hasContent) {
            key(document, reader.unit, novelLayoutKey(preferences)) {
                NovelTextViewport(document, currentOffset, currentImageAnchor, positionKnown, reader.images, preferences, autoScroll, settingsOpen || chaptersOpen || busy || message != null,
                    { settingsOpen = true }, controlsVisible, ::tapAction, Modifier.weight(1f).fillMaxWidth()) { offset, permille, imageAnchor ->
                    currentOffset = offset
                    currentImageAnchor = imageAnchor
                    positionKnown = true
                    onPosition(reader.unit, offset, permille, imageAnchor)
                }
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (!busy && document != null) Text("This chapter contains no readable text.")
            }
        }
        message?.let { MidnightInlineNotice(it) }
        onLeaveUnsaved?.let { ReaderUnsavedExit(!busy, onRetrySave, it) }
        if (controlsVisible) {
        MidnightQuietAction("Choose chapter", { chaptersOpen = true }, enabled = !busy && chapters.isNotEmpty())
        MidnightQuietAction("Reader settings", { settingsOpen = true }, enabled = !busy && settings != null)
        if (!busy && document == null) MidnightQuietAction("Retry chapter", { onRead(reader.unit, reader.preview) })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MidnightQuietAction("Previous chapter", { reader.previous?.let { onRead(it, reader.preview) } }, Modifier.weight(1f), enabled = !busy && reader.previous != null && reader.previous.unavailable == null)
            MidnightQuietAction("Next chapter", { reader.next?.let { onRead(it, reader.preview) } }, Modifier.weight(1f), enabled = !busy && reader.next != null && reader.next.unavailable == null)
        }
        MidnightFilledAction("Back to chapters", onClose)
        }
    }
    if (settingsOpen && settings != null) ReaderSettingsDialog(reader.unit, settings, onClose = { settingsOpen = false })
    if (chaptersOpen) ReaderChapterPicker(chapters, reader.unit, { chaptersOpen = false; onRead(it, reader.preview) }, { chaptersOpen = false })
}

@Composable
private fun NovelTextViewport(source: NovelDocument, restoredOffset: Int, restoredImageAnchor: String?, hasSavedPosition: Boolean, images: SourceImageReaderState?, preferences: ReaderPreferences,
    autoScroll: MutableState<Boolean>, paused: Boolean, onMenu: () -> Unit, controlsVisible: Boolean,
    onAction: (ReaderTapAction) -> Unit, modifier: Modifier, onPosition: (Int, Int, String?) -> Unit) {
    val fontSize = preferences.number("fontSize")
    val lineHeight = fontSize * preferences.number("lineHeight")
    val physicalLineHeight = with(LocalDensity.current) { maxOf(lineHeight.sp.toPx(), (fontSize * 2).sp.toPx()) }
    // A large accessibility font in a narrow column must not create a text item above layout's height limit.
    val maximum = (60_000 / physicalLineHeight).toInt().coerceIn(2, 2048)
    var adapted by remember(source, maximum) { mutableStateOf<NovelDocument?>(if (maximum == 2048) source else null) }
    LaunchedEffect(source, maximum) { if (adapted == null) adapted = source.withBlockUnits(maximum) }
    val document = adapted
    if (document == null) { Box(modifier) { LinearProgressIndicator(Modifier.fillMaxWidth()) }; return }
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    key(document, density.density, density.fontScale, configuration.screenWidthDp, configuration.screenHeightDp) {
        if (preferences.flag("novelPaginated"))
            NovelBookPages(document, restoredOffset, restoredImageAnchor, hasSavedPosition, images, preferences, autoScroll, paused, onMenu, controlsVisible, onAction, modifier, onPosition)
        else NovelTextList(document, restoredOffset, restoredImageAnchor, hasSavedPosition, images, preferences, autoScroll, paused, onMenu, controlsVisible, onAction, modifier, onPosition)
    }
}

@Composable
private fun NovelTextList(document: NovelDocument, restoredOffset: Int, restoredImageAnchor: String?, hasSavedPosition: Boolean, images: SourceImageReaderState?, preferences: ReaderPreferences,
    autoScroll: MutableState<Boolean>, paused: Boolean, onMenu: () -> Unit, controlsVisible: Boolean,
    onAction: (ReaderTapAction) -> Unit, modifier: Modifier, onPosition: (Int, Int, String?) -> Unit) {
    val initialOffset = remember(document) { restoredOffset }
    val background = novelReaderBackground(preferences)
    val style = novelReaderStyle(preferences, background)
    val letter = preferences.number("letterSpacing")
    val word = preferences.number("wordSpacing")
    val list = rememberLazyListState()
    val visibleIllustrations by remember(document, list) { derivedStateOf {
        list.layoutInfo.visibleItemsInfo.asSequence().map { it.index }
            .filter { document.blocks.getOrNull(it)?.illustration != null }.take(2).toSet()
    } }
    val layouts = remember { mutableMapOf<Int, TextLayoutResult>() }
    val imagePositions = remember { mutableStateMapOf<Int, Double>() }
    var layoutRevision by remember { mutableIntStateOf(0) }
    var restored by remember { mutableStateOf(false) }
    var userMoved by remember { mutableStateOf(false) }
    var touching by remember { mutableStateOf(false) }
    var listOwnsFocus by remember { mutableStateOf(true) }
    val currentPosition by rememberUpdatedState(onPosition)
    val focus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    LaunchedEffect(paused) { if (!paused && restored) focus.requestFocus() }
    val pixelDensity = LocalDensity.current.density
    Column(modifier.background(background)) {
    val pendingImage = document.blocks.getOrNull(list.firstVisibleItemIndex)?.illustration != null && imagePositions[list.firstVisibleItemIndex] == null
    ReaderAutoScrollControl(preferences, autoScroll, paused || touching || list.isScrollInProgress || !restored || pendingImage,
        paged = false, showButton = controlsVisible) { step ->
        if (!list.canScrollForward) false else {
            userMoved = true
            try { list.scrollBy(step.pixels * pixelDensity) }
            catch (_: CancellationException) { currentCoroutineContext().ensureActive() }
            list.canScrollForward
        }
    }
    if (!paused) ReaderVolumeKeys(preferences) { direction ->
        userMoved = true
        scope.launch { list.scrollBy(direction * (list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset) * 0.85f) }
    }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { if (it is DragInteraction.Start) userMoved = true }
    }
    LaunchedEffect(document) {
        val imageAnchor = parseImageReadingAnchor(restoredImageAnchor)
        val imageIndex = imageAnchor?.let { anchor -> document.blocks.indexOfFirst { it.illustration?.pageId == anchor.first } } ?: -1
        val index = imageIndex.takeIf { it >= 0 } ?: document.blockAt(initialOffset, preferText = hasSavedPosition) ?: return@LaunchedEffect
        if (!userMoved) {
            list.scrollToItem(index)
            val layout = if (document.blocks[index].illustration != null) null else withTimeoutOrNull(3000) {
                snapshotFlow { layoutRevision }.first { layouts[index] != null }
                layouts[index]
            }
            if (layout != null && !userMoved) {
                val within = (initialOffset - document.blocks[index].start).coerceIn(0, document.blocks[index].text.length)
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
                val imageId = block.illustration?.pageId
                if (block.illustration != null) {
                    val fraction = imagePositions[index]
                    if (imageId != null && fraction != null) currentPosition(block.start,
                        document.permille(block.start, atEnd = !list.canScrollForward && fraction == 1.0, pageId = imageId, fraction = fraction),
                        imageReadingAnchor(imageId, fraction))
                } else {
                    val layout = layouts[index]
                    val offset = block.start + (layout?.let { it.getLineStart(it.getLineForVerticalPosition(position.second.toFloat())) } ?: 0)
                    currentPosition(offset, document.permille(offset, atEnd = !list.canScrollForward), null)
                }
            }
        }
    }
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
    val margin = minOf(preferences.number("marginWidth").dp, maxWidth / 4)
    val imageHeight = maxOf(160.dp, maxHeight)
    LazyColumn(Modifier.fillMaxSize().readerTapInput(preferences, scroll = true, rtl = false, enabled = !paused && restored) { action ->
        when (action) {
            ReaderTapAction.scrollUp, ReaderTapAction.prevPage, ReaderTapAction.scrollDown, ReaderTapAction.nextPage -> {
                val step = if (action == ReaderTapAction.scrollUp || action == ReaderTapAction.prevPage) -1 else 1
                userMoved = true
                scope.launch { list.scrollBy(step * (list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset) * .85f) }
            }
            else -> onAction(action)
        }
    }.pointerInput(Unit) {
        try {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                touching = true
                do { val event = awaitPointerEvent(PointerEventPass.Initial) } while (event.changes.any { it.pressed })
                touching = false
            }
        } finally { touching = false }
    }.focusRequester(focus).focusHighlight().onFocusChanged { listOwnsFocus = it.isFocused }.onPreviewKeyEvent { event ->
        if (!paused && event.type == KeyEventType.KeyDown && event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
            onMenu(); return@onPreviewKeyEvent true
        }
        val direction = when (event.key) { Key.DirectionDown, Key.PageDown -> 1; Key.DirectionUp, Key.PageUp -> -1; else -> 0 }
        if (!paused && listOwnsFocus && event.type == KeyEventType.KeyDown && direction != 0 && (if (direction > 0) list.canScrollForward else list.canScrollBackward)) {
            userMoved = true
            scope.launch { list.scrollBy(direction * (list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset) * 0.75f) }
            true
        } else false
    }.focusable(), state = list, userScrollEnabled = !paused, contentPadding = PaddingValues(horizontal = margin, vertical = 16.dp)) {
        itemsIndexed(document.blocks) { index, block ->
            DisposableEffect(index) { onDispose { layouts.remove(index) } }
            val illustration = block.illustration
            if (illustration != null) {
                val page = illustration.pageId?.let { images?.pageIds?.indexOf(it) } ?: -1
                if (images == null || page < 0) Box(Modifier.fillMaxWidth().height(imageHeight).padding(16.dp)) {
                    Column {
                        Text("Illustration unavailable: unsupported image reference.", maxLines = 3, overflow = TextOverflow.Ellipsis)
                        if (illustration.alt.isNotBlank()) Text(illustration.alt, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    val initial = parseImageReadingAnchor(restoredImageAnchor)?.takeIf { it.first == illustration.pageId }?.second ?: 0.0
                    NovelIllustrationView(images, page, illustration.alt, initial, preferences, paused || !restored || index !in visibleIllustrations, controlsVisible,
                        AppGraph.isTv && restored && list.firstVisibleItemIndex == index,
                        Modifier.fillMaxWidth().height(imageHeight), onPosition = { fraction ->
                            if (fraction == null) imagePositions.remove(index) else imagePositions[index] = fraction
                            layoutRevision++
                        }, onTurn = { step ->
                            val target = index + step
                            if (paused || !restored || target !in document.blocks.indices) false else {
                                userMoved = true
                                scope.launch { list.scrollToItem(target); focus.requestFocus() }
                                true
                            }
                        }, onAction = onAction)
                }
            } else {
                val text = remember(document, block, letter, word) { novelWordSpacing(block.text, letter, word, document.styles, block.start) }
                val paragraph = if (block.paragraphEnd) preferences.number("paragraphSpacing").dp else 0.dp
                Text(text, Modifier.padding(bottom = paragraph), style = style, onTextLayout = {
                    layouts[index] = it; layoutRevision++
                })
            }
        }
    }
    }
    }
}
