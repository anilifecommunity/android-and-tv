package com.anilili.ui.sources

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.anilili.data.reading.*
import com.anilili.data.AppGraph
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
internal fun NovelBookPages(document: NovelDocument, restoredOffset: Int, restoredImageAnchor: String?, hasSavedPosition: Boolean,
    images: SourceImageReaderState?, preferences: ReaderPreferences,
    autoScroll: MutableState<Boolean>, paused: Boolean, onMenu: () -> Unit, controlsVisible: Boolean,
    onAction: (ReaderTapAction) -> Unit, modifier: Modifier, onPosition: (Int, Int, String?) -> Unit) {
    val background = novelReaderBackground(preferences)
    val style = novelReaderStyle(preferences, background)
    val measuredStyle = remember(style) { style.copy(color = Color.Unspecified) }
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val measureGate = remember(measurer) { Mutex() }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var pages by remember(document) { mutableStateOf<NovelPagination?>(null) }
    var restored by remember(document) { mutableStateOf(false) }
    var failed by remember(document) { mutableStateOf(false) }
    var retry by remember(document) { mutableIntStateOf(0) }
    var touching by remember(document) { mutableStateOf(false) }
    var pagerOwnsFocus by remember(document) { mutableStateOf(true) }
    var restoreAnchor by remember(document) { mutableIntStateOf(restoredOffset) }
    var restoreImage by remember(document) { mutableStateOf(restoredImageAnchor) }
    val latestAnchor by rememberUpdatedState(restoredOffset)
    val latestImage by rememberUpdatedState(restoredImageAnchor)
    val latestKnown by rememberUpdatedState(hasSavedPosition)
    val currentPaused by rememberUpdatedState(paused)
    val currentPosition by rememberUpdatedState(onPosition)
    val painted = remember(document) { mutableStateMapOf<Int, Boolean>() }
    val imagePositions = remember(document) { mutableStateMapOf<Int, Double>() }
    val pager = rememberPagerState(pageCount = { pages?.size ?: 1 })
    suspend fun turn(step: Int): Boolean {
        val count = pages?.size ?: return false
        val target = pager.settledPage + step
        if (!restored || currentPaused || target !in 0 until count) return false
        try { pager.scrollToPage(target) }
        catch (_: CancellationException) { currentCoroutineContext().ensureActive() }
        return true
    }
    LaunchedEffect(paused, restored) { if (!paused && restored) focus.requestFocus() }
    LaunchedEffect(pages) {
        val pagination = pages ?: return@LaunchedEffect
        var lastPage: Int? = null
        var offset = restoreAnchor
        snapshotFlow { Triple(pager.settledPage, pager.isScrollInProgress,
            restored && !currentPaused && painted[pager.settledPage] == true) to imagePositions[pager.settledPage] }.collect { (status, fraction) ->
            val (page, moving, ready) = status
            if (ready && !moving && page in 0 until pagination.size) {
                if (lastPage != page) {
                    offset = if (lastPage == null) restoreAnchor.coerceIn(pagination.start(page), pagination.end(page)) else pagination.start(page)
                    lastPage = page
                }
                val image = pagination.illustrations[page]
                if (image == null) currentPosition(offset, document.permille(offset, page == pagination.size - 1), null)
                else if (image.pageId != null && fraction != null) currentPosition(image.offset,
                    document.permille(image.offset, page == pagination.size - 1 && fraction == 1.0, image.pageId, fraction),
                    imageReadingAnchor(image.pageId, fraction))
            }
        }
    }
    Column(modifier.background(background)) {
        key(pager.settledPage) {
            ReaderAutoScrollControl(preferences, autoScroll,
                paused || touching || !restored || pager.isScrollInProgress || painted[pager.settledPage] != true,
                paged = true, showButton = controlsVisible) {
                if (pages == null || !restored || currentPaused || touching || pager.isScrollInProgress) true else turn(1)
            }
        }
        if (!paused && restored) ReaderVolumeKeys(preferences) { step -> scope.launch { turn(step) } }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val margin = minOf(preferences.number("marginWidth").dp, maxWidth / 4)
            val width = constraints.maxWidth - with(density) { margin.roundToPx() } * 2
            val height = constraints.maxHeight - with(density) { 16.dp.roundToPx() } * 2
            val paragraph = preferences.number("paragraphSpacing").dp
            val gap = with(density) { paragraph.roundToPx() }
            val letter = preferences.number("letterSpacing")
            val word = preferences.number("wordSpacing")
            LaunchedEffect(document, measurer, width, height, measuredStyle, gap, letter, word, retry) {
                pages = null; restored = false; failed = false; painted.clear()
                val anchor = latestAnchor
                val imageAnchor = latestImage
                val known = latestKnown
                try {
                    val next = withContext(Dispatchers.Default) {
                        measureGate.withLock { layoutNovelPages(document, measurer, measuredStyle, width, height, gap, letter, word) }
                    }
                    restoreAnchor = anchor
                    restoreImage = imageAnchor
                    pages = next
                    pager.scrollToPage(next.restoredPage(anchor, imageAnchor, known))
                    restored = true
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: OutOfMemoryError) { pages = null; failed = true }
                catch (_: Exception) { pages = null; failed = true }
            }
            val pagination = pages
            if (pagination != null) {
                HorizontalPager(state = pager, userScrollEnabled = !paused && restored, verticalAlignment = Alignment.Top,
                    modifier = Modifier.fillMaxSize().padding(horizontal = margin, vertical = 16.dp)
                        .alpha(if (restored) 1f else 0f).focusRequester(focus).focusHighlight()
                        .readerTapInput(preferences, scroll = false, rtl = direction == LayoutDirection.Rtl, enabled = !paused && restored) { action ->
                            when (action) {
                                ReaderTapAction.nextPage, ReaderTapAction.scrollDown -> scope.launch { turn(1) }
                                ReaderTapAction.prevPage, ReaderTapAction.scrollUp -> scope.launch { turn(-1) }
                                else -> onAction(action)
                            }
                        }
                        .pointerInput(Unit) {
                            try {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    touching = true
                                    do { val event = awaitPointerEvent(PointerEventPass.Initial) } while (event.changes.any { it.pressed })
                                    touching = false
                                }
                            } finally { touching = false }
                        }.onFocusChanged { pagerOwnsFocus = it.isFocused }.onPreviewKeyEvent { event ->
                            if (!paused && event.type == KeyEventType.KeyDown && event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
                                onMenu(); return@onPreviewKeyEvent true
                            }
                            val step = when (event.key) {
                                Key.PageDown, Key.DirectionDown -> 1
                                Key.PageUp, Key.DirectionUp -> -1
                                Key.DirectionRight -> readerHorizontalPageStep(if (direction == LayoutDirection.Rtl) "rtl" else "ltr", true)
                                Key.DirectionLeft -> readerHorizontalPageStep(if (direction == LayoutDirection.Rtl) "rtl" else "ltr", false)
                                else -> 0
                            }
                            if (!paused && restored && pagerOwnsFocus && event.type == KeyEventType.KeyDown && step != 0 &&
                                pager.settledPage + step in 0 until pagination.size) { scope.launch { turn(step) }; true } else false
                        }.focusable()) { page ->
                    DisposableEffect(pagination, page) { onDispose { painted.remove(page) } }
                    val illustration = pagination.illustrations[page]
                    if (illustration != null) {
                        val sourcePage = illustration.pageId?.let { images?.pageIds?.indexOf(it) } ?: -1
                        if (images == null || sourcePage < 0) Column(Modifier.fillMaxSize()) {
                            MidnightInlineNotice("Illustration unavailable: unsupported image reference.")
                            if (illustration.alt.isNotBlank()) Text(illustration.alt, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        } else {
                            val initial = imagePositions[page] ?: parseImageReadingAnchor(restoreImage)
                                ?.takeIf { it.first == illustration.pageId }?.second ?: 0.0
                            NovelIllustrationView(images, sourcePage, illustration.alt, initial, preferences,
                                paused || !restored || pager.isScrollInProgress || pager.settledPage != page, controlsVisible,
                                AppGraph.isTv && restored && pager.settledPage == page, Modifier.fillMaxSize(),
                                onPosition = { fraction ->
                                    painted[page] = fraction != null
                                    if (fraction != null) imagePositions[page] = fraction
                                }, onTurn = { step ->
                                    val target = page + step
                                    if (paused || !restored || pager.isScrollInProgress || target !in 0 until pagination.size) false
                                    else { scope.launch { turn(step) }; true }
                                }, onAction = onAction)
                        }
                    } else {
                      val blocks = remember(document, pagination, page) {
                          document.sliceBlocks(pagination.start(page), pagination.end(page)).filter { it.illustration == null }
                      }
                      Column(Modifier.fillMaxWidth()) {
                        for (block in blocks) {
                            val text = remember(document, block, letter, word) { novelWordSpacing(block.text, letter, word, document.styles, block.start) }
                            Text(text, Modifier.padding(bottom = if (block.paragraphEnd) paragraph else 0.dp), style = style,
                                onTextLayout = { painted[page] = true })
                        }
                      }
                    }
                }
            } else if (failed) {
                Column {
                    MidnightInlineNotice("This text does not fit book pages with these settings. Choose scrolling in Reader settings.")
                    MidnightQuietAction("Retry pages", { retry++ })
                }
            }
            if (!restored && !failed) CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
        if (controlsVisible) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            MidnightQuietAction("Previous", { scope.launch { turn(-1) } }, Modifier.weight(1f), enabled = !paused && restored && pager.settledPage > 0)
            Text(pages?.let { "${pager.settledPage + 1} / ${it.size}" } ?: "Preparing pages", Modifier.weight(1f),
                textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
            MidnightQuietAction("Next", { scope.launch { turn(1) } }, Modifier.weight(1f),
                enabled = !paused && restored && pager.settledPage + 1 < (pages?.size ?: 1))
        }
    }
}
