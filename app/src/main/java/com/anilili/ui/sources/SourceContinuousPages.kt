package com.anilili.ui.sources

import androidx.compose.foundation.focusable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import com.anilili.data.AppGraph
import com.anilili.data.device.hasConservativeMemoryBudget
import com.anilili.data.reading.*
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

internal suspend fun SourceImageReaderState.stripShape(page: Int, crop: Boolean): SourceStripShape = withContext(Dispatchers.IO) {
    verifyPage(page)
    val descriptor = (chapterSource?.manifest ?: archive?.manifest)?.pages?.getOrNull(page)
    if (!crop && descriptor?.width != null) {
        val shape = SourceStripShape(descriptor.width, requireNotNull(descriptor.height))
        verifyPage(page)
        return@withContext shape
    }
    val shape = loadPage(page).use { image ->
        if (!crop) SourceStripShape(image.width, image.height) else {
            val tiled = SourceTiledPage.open(image, 1024 * 1024)
            try { SourceStripShape(image.width, image.height, tiled.contentBounds()) } finally { tiled.close() }
        }
    }
    verifyPage(page)
    shape
}

/** Real source rows in a lazy strip; each native view is only a bounded visible tile band. */
@Composable
internal fun SourceContinuousPages(reader: SourceImageReaderState, preferences: ReaderPreferences, paused: Boolean,
    controlsVisible: Boolean, autoScroll: MutableState<Boolean>, onAction: (ReaderTapAction) -> Unit, onMenu: () -> Unit,
    modifier: Modifier, firstShape: SourceStripShape? = null, onPosition: (Int, Double) -> Unit) {
    val crop = preferences.flag("cropBorders")
    val pageIds = remember(reader) { sourceStripPageIds(reader.unit, reader.pageIds) }
    val pageIndices = remember(pageIds) { pageIds.withIndex().associate { it.value to it.index } }
    val shapes = remember(reader, crop) { mutableStateMapOf<String, SourceStripShape>().apply { if (!crop && firstShape != null) put(pageIds.first(), firstShape) } }
    val failed = remember(reader, crop) { mutableStateMapOf<String, Boolean>() }
    val attempts = remember(reader, crop) { mutableStateMapOf<String, Int>() }
    val painted = remember(reader, crop) { mutableStateMapOf<String, Boolean>() }
    val views = remember(reader, crop) { mutableMapOf<String, SourcePageView>() }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = reader.page)
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var currentPage by remember(reader) { mutableIntStateOf(reader.page) }
    var counterPage by remember(reader) { mutableIntStateOf(reader.page) }
    var currentFraction by remember(reader) { mutableDoubleStateOf(reader.fraction) }
    var zoom by remember(reader) { mutableDoubleStateOf(1.0) }
    var horizontal by remember(reader) { mutableDoubleStateOf(0.0) }
    var prepared by remember(reader) { mutableStateOf(false) }
    var pinching by remember(reader) { mutableStateOf(false) }
    var pinchScale by remember(reader) { mutableFloatStateOf(1f) }
    var pinchX by remember(reader) { mutableFloatStateOf(0f) }
    var pinchY by remember(reader) { mutableFloatStateOf(0f) }
    var pendingAnchor by remember(reader) { mutableStateOf<SourceStripAnchor?>(null) }
    val currentPaused by rememberUpdatedState(paused)
    val currentPosition by rememberUpdatedState(onPosition)
    val fitted = remember(preferences) { preferences.widthFitted() }
    val density = LocalDensity.current
    val ready = list.layoutInfo.visibleItemsInfo.isNotEmpty() && list.layoutInfo.visibleItemsInfo.all { painted[it.key as? String] == true }
    val background = when (preferences.text("mangaBackground")) {
        "white" -> Color.White; "gray" -> Color(0xFF121212); "system" -> MaterialTheme.colorScheme.background; else -> Color.Black
    }.toArgb()
    fun window(step: Int) {
        if (!paused && prepared) scope.launch { list.animateScrollBy(step * list.layoutInfo.viewportSize.height * .85f) }
    }
    fun action(action: ReaderTapAction) {
        when (action) {
            ReaderTapAction.nextPage, ReaderTapAction.scrollDown -> window(1)
            ReaderTapAction.prevPage, ReaderTapAction.scrollUp -> window(-1)
            else -> onAction(action)
        }
    }
    Column(modifier.background(Color(background))) {
        ReaderAutoScrollControl(preferences, autoScroll, paused || pinching || !prepared || !ready || list.isScrollInProgress,
            paged = false, showButton = controlsVisible) { step ->
            if (!list.canScrollForward) false else { list.scrollBy(step.pixels * density.density); true }
        }
        if (!paused && prepared) ReaderVolumeKeys(preferences, ::window)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            if (width <= 0 || height <= 0) return@BoxWithConstraints
            val known = pageIds.mapIndexedNotNull { index, key -> shapes[key]?.let { index to it } }.toMap()
            val latestKnown by rememberUpdatedState(known)
            val context = LocalContext.current
            val conservative = hasConservativeMemoryBudget(context)
            val allowance = maxOf(4, sourceTileMemoryBudget(Runtime.getRuntime().maxMemory(), AppGraph.isTv,
                conservative, width, height) - 1024 * 1024)
            val result = remember(pageIds, known, width, height, zoom) { runCatching { SourceStripLayout(pageIds, known, width, height, zoom) } }
            val layout = result.getOrNull()
            if (layout == null) {
                SideEffect { prepared = false }
                MidnightInlineNotice("This strip exceeds the reader's layout limit. Choose paged mode in Reader settings.")
                return@BoxWithConstraints
            }
            val pages = remember(reader, crop, width, height, zoom, allowance) { SourceStripPages { key ->
                val page = pageIndices.getValue(key)
                val shape = latestKnown.getValue(page)
                val pageHeight = shape.content.height * width.toDouble() * zoom / shape.content.width
                val tiled = pageHeight > height * 2.0
                // Shared caches and evicted frame leases need separate transition headroom.
                val budget = if (tiled) maxOf(4, allowance / 12) else layout.bitmapBudget(allowance, minOf(height.toDouble(), pageHeight).toInt().coerceAtLeast(1))
                SourceTiledPage.open(reader.loadPage(page), budget, openRegion = { if (tiled) SourceTileDecoder.open(it) else null })
            } }
            DisposableEffect(pages) { onDispose { pages.close() } }
            val restore = remember(reader, crop, width, height, zoom) { currentPage to currentFraction }
            var restored by remember(reader, crop, width, height, zoom) { mutableStateOf(false) }
            val latestLayout by rememberUpdatedState(layout)
            val latestRestored by rememberUpdatedState(restored)
            SideEffect { prepared = restored }
            val visible = list.layoutInfo.visibleItemsInfo.map { it.index }.toSet()
            LaunchedEffect(reader, crop, restore, attempts[pageIds[restore.first]], paused) {
                val page = restore.first
                val key = pageIds[page]
                if (!paused && shapes[key] == null) try {
                    shapes[key] = reader.stripShape(page, crop); failed.remove("page:$key")
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed["page:$key"] = true }
            }
            LaunchedEffect(reader, crop, currentPage, restored, paused, ready, preferences.number("preloadCount")) {
                if (restored && !paused && ready) {
                    val count = preferences.preloadCount(conservative)
                    for (next in currentPage + 1..minOf(reader.pageCount - 1, currentPage + count)) try {
                        if (shapes[pageIds[next]] == null) shapes[pageIds[next]] = reader.stripShape(next, crop)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { break } // A visible page retains its own retry.
                }
            }
            LaunchedEffect(layout, restored, pendingAnchor) {
                if ((!restored || pendingAnchor != null) && known[pendingAnchor?.page ?: restore.first] != null) {
                    val (index, offset) = pendingAnchor?.let(layout::itemAtSource) ?: layout.itemFor(restore.first, restore.second)
                    list.scrollToItem(index, offset)
                    pendingAnchor = null
                    restored = true
                    focus.requestFocus()
                }
            }
            LaunchedEffect(layout) {
                snapshotFlow {
                    val items = list.layoutInfo.visibleItemsInfo.filter { it.index in 0 until layout.size && it.key == layout.band(it.index).key }
                    if (!restored || pinching || pendingAnchor != null || currentPaused || items.isEmpty()) null else {
                        val first = items.first()
                        val band = layout.band(first.index)
                        if (painted[band.key] != true) null else {
                            val last = items.last()
                            val lastBand = layout.band(last.index)
                            if (!list.canScrollForward && lastBand.page == reader.pageCount - 1 && lastBand.last && items.all { painted[it.key as? String] == true })
                                Triple(lastBand.page, 1.0, lastBand.page)
                            else {
                                val visiblePixels = items.filter { painted[it.key as? String] == true }.associate { item ->
                                    item.index to maxOf(0, minOf(list.layoutInfo.viewportEndOffset, item.offset + layout.band(item.index).height) -
                                        maxOf(list.layoutInfo.viewportStartOffset, item.offset))
                                }
                                Triple(band.page, layout.fractionAt(first.index, list.firstVisibleItemScrollOffset), layout.mostVisiblePage(visiblePixels) ?: band.page)
                            }
                        }
                    }
                }.collect { position -> if (position != null) {
                    currentPage = position.first; currentFraction = position.second
                    counterPage = position.third
                    currentPosition(position.first, position.second)
                } }
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            LazyColumn(state = list, userScrollEnabled = !paused && restored && !pinching,
                modifier = Modifier.fillMaxSize().clipToBounds().graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f); scaleX = pinchScale; scaleY = pinchScale; translationX = pinchX; translationY = pinchY
                    }.focusRequester(focus).focusHighlight()
                    .readerTapInput(preferences, scroll = true, rtl = false, enabled = !paused && restored, onAction = ::action)
                    .pointerInput(paused, width, height) {
                        if (paused) return@pointerInput
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            if (!latestRestored) return@awaitEachGesture
                            var anchor: SourceStripAnchor? = null
                            var startX = 0f; var startY = 0f; var endX = 0f; var endY = 0f
                            val startZoom = zoom
                            val startHorizontal = horizontal
                            try { do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.changes.count { it.pressed && it.previousPressed } >= 2) {
                                    val factor = event.calculateZoom().toDouble()
                                    val center = event.calculateCentroid(useCurrent = false)
                                    val pan = event.calculatePan()
                                    if (factor.isFinite() && factor > 0 && center.x.isFinite() && center.y.isFinite() && pan.x.isFinite() && pan.y.isFinite()) {
                                        if (!pinching) {
                                            startX = center.x.coerceIn(0f, width.toFloat()); startY = center.y.coerceIn(0f, height.toFloat())
                                            val actual = latestLayout
                                            val item = list.layoutInfo.visibleItemsInfo.firstOrNull { center.y >= it.offset && center.y < it.offset + it.size &&
                                                it.index in 0 until actual.size && it.key == actual.band(it.index).key }
                                            anchor = item?.let { actual.sourceAnchor(it.index, (center.y - it.offset).toDouble(), center.y.toDouble()) }
                                            pinching = true
                                        }
                                        endX = (center.x + pan.x).coerceIn(0f, width.toFloat()); endY = (center.y + pan.y).coerceIn(0f, height.toFloat())
                                        pinchScale = (pinchScale * factor).coerceIn(1.0 / startZoom, 4.0 / startZoom).toFloat()
                                        pinchX = endX - startX * pinchScale; pinchY = endY - startY * pinchScale
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (pinching || event.changes.count { it.pressed } >= 2) event.changes.forEach { it.consume() }
                            } while (event.changes.any { it.pressed })
                            if (pinching) {
                                val next = (startZoom * pinchScale).coerceIn(1.0, 4.0)
                                horizontal = ((startHorizontal + startX) / startZoom * next - endX).coerceIn(0.0, width * (next - 1))
                                pendingAnchor = anchor?.copy(screenY = endY.toDouble())
                                zoom = next
                            }
                            } finally { pinching = false; pinchScale = 1f; pinchX = 0f; pinchY = 0f }
                        }
                    }.onPreviewKeyEvent { event ->
                        if (!paused && event.type == KeyEventType.KeyDown) when (event.key) {
                            Key.DirectionDown, Key.PageDown -> { window(1); true }
                            Key.DirectionUp, Key.PageUp -> { window(-1); true }
                            Key.DirectionLeft -> { horizontal = maxOf(0.0, horizontal - width * .5); true }
                            Key.DirectionRight -> { horizontal = minOf(width * (zoom - 1), horizontal + width * .5); true }
                            else -> if (event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MENU) { onMenu(); true } else false
                        } else false
                    }.focusable()) {
                items(count = layout.size, key = { layout.band(it).key }) { index ->
                    val band = layout.band(index)
                    val pageKey = pageIds[band.page]
                    val attempt = attempts[pageKey] ?: 0
                    LaunchedEffect(pageKey, crop, attempt, index in visible, paused) {
                        if (!paused && band.page != restore.first && index in visible && shapes[pageKey] == null) try {
                            shapes[pageKey] = reader.stripShape(band.page, crop); failed.remove("page:$pageKey")
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failed["page:$pageKey"] = true }
                    }
                    Box(Modifier.fillMaxWidth().height(with(density) { band.height.toDp() }).clipToBounds()) {
                        if (failed[band.key] == true || failed["page:$pageKey"] == true) Column(Modifier.align(Alignment.Center)) {
                            MidnightInlineNotice("Page ${band.page + 1} could not be loaded.")
                            MidnightQuietAction("Retry page", {
                                failed.remove(band.key); failed.remove("page:$pageKey"); attempts[pageKey] = attempt + 1
                            })
                        } else if (band.content != null && !paused && restored && index in visible) key(band.content, width, height, zoom, attempt) {
                            AndroidView(modifier = Modifier.wrapContentSize(Alignment.TopStart, unbounded = true)
                                .requiredWidth(with(density) { (width * zoom).toFloat().toDp() }).fillMaxHeight()
                                .graphicsLayer { translationX = -horizontal.toFloat() }, factory = { context ->
                                SourcePageView(context, open = { _, _ -> pages.acquire(pageKey) }, verify = { reader.verifyPage(band.page) }, initialFraction = 0.0,
                                    position = { painted[band.key] = true }, turn = { false }, failed = { failed[band.key] = true; painted.remove(band.key) },
                                    initialPreferences = fitted, loading = { if (it) painted.remove(band.key) }, contentOverride = band.content
                                ).also { views[band.key] = it; it.isEnabled = false; it.isFocusable = false; it.contentDescription = "Page ${band.page + 1}" }
                            }, update = { it.configure(fitted, background) }, onRelease = {
                                if (views[band.key] === it) { views.remove(band.key); painted.remove(band.key) }
                                it.dispose()
                            })
                        }
                        if (painted[band.key] != true && failed[band.key] != true && failed["page:$pageKey"] != true)
                            CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                    if (band.last && band.page < reader.pageCount - 1) Spacer(Modifier.height(preferences.number("webtoonPageGap").dp))
                }
            }
            }
        }
        if (controlsVisible) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (preferences.flag("showPageNumber")) Text("${counterPage + 1} / ${reader.pageCount}")
            MidnightQuietAction("Zoom out", { zoom = maxOf(1.0, zoom / 1.5) }, enabled = !paused && zoom > 1.0)
            MidnightQuietAction("Fit width", { zoom = 1.0; horizontal = 0.0 }, enabled = !paused)
            MidnightQuietAction("Zoom in", { zoom = minOf(4.0, zoom * 1.5) }, enabled = !paused && zoom < 4.0)
        }
    }
}
