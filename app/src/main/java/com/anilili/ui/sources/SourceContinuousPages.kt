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
import com.anilili.data.extensions.CompiledBrowserRequest
import com.anilili.data.extensions.SourceBrowserActionRequired
import com.anilili.data.device.hasConservativeMemoryBudget
import com.anilili.data.reading.*
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

internal suspend fun SourceImageReaderState.stripShape(page: Int, crop: Boolean, allowBrowser: Boolean = false): SourceStripShape = withContext(Dispatchers.IO) {
    verifyPage(page)
    val descriptor = (chapterSource?.manifest ?: archive?.manifest)?.pages?.getOrNull(page)
    if (!crop && descriptor?.width != null) {
        val shape = SourceStripShape(descriptor.width, requireNotNull(descriptor.height))
        verifyPage(page)
        return@withContext shape
    }
    val shape = loadPage(page, allowBrowser).use { image ->
        if (!crop) SourceStripShape(image.width, image.height) else {
            val tiled = SourceTiledPage.open(image, 1024 * 1024)
            try { SourceStripShape(image.width, image.height, tiled.contentBounds()) } finally { tiled.close() }
        }
    }
    verifyPage(page)
    shape
}

/** Real source rows in a lazy strip; each native view is only a bounded visible tile band. */
private data class StripPosition(val cursor: Int, val fraction: Double, val counter: Int, val savedPage: Int, val savedFraction: Double)

@Composable
internal fun SourceContinuousPages(reader: SourceImageReaderState, preferences: ReaderPreferences, paused: Boolean,
    controlsVisible: Boolean, autoScroll: MutableState<Boolean>, onAction: (ReaderTapAction) -> Unit, onMenu: () -> Unit,
    modifier: Modifier, firstShape: SourceStripShape? = null,
    initialPage: Int = reader.page, initialFraction: Double = reader.fraction,
    translations: List<ReaderTranslationPresentation> = emptyList(),
    onTranslationCounter: (SourceImageReaderState, Int) -> Unit = { _, _ -> },
    onTranslationViewports: (List<ReaderTranslationPage>) -> Unit = {},
    onTranslationPage: (() -> ReaderTranslationPage?) -> Unit = {},
    onCursor: (SourceImageReaderState, Int, Double) -> Unit = { _, _, _ -> },
    onVerification: (SourceImageReaderState, Int, Double, CompiledBrowserRequest) -> Unit = { _, _, _, _ -> },
    onPosition: (SourceImageReaderState, Int, Double) -> Unit) {
    val crop = preferences.flag("cropBorders")
    val strip = reader.strip
    val snapshot = strip?.snapshot?.collectAsState()?.value ?: remember(reader) { SourceStripSnapshot(listOf(reader)) }
    // Capture the live paged cursor once on entry; scrolling then owns its own anchor.
    val start = remember(reader) {
        val retained = strip?.viewport
        if (retained != null) snapshot.startAt(retained.reader, retained.page, retained.fraction)
        else snapshot.startAt(reader, initialPage, initialFraction)
    }
    val preparing = strip?.preparing?.collectAsState()?.value == true
    val preparationFailed = strip?.failed?.collectAsState()?.value == true
    val pageIds = remember(snapshot) { snapshot.pages.map { it.key } }
    val latestIds by rememberUpdatedState(pageIds)
    val pageIndices = remember(pageIds) { pageIds.withIndex().associate { it.value to it.index } }
    val pageSources = remember(snapshot) { snapshot.pages.associateBy { it.key } }
    val latestSources by rememberUpdatedState(pageSources)
    val shapes = remember(reader, crop) { mutableStateMapOf<String, SourceStripShape>().apply {
        if (!crop && firstShape != null) snapshot.pages.firstOrNull { it.reader === reader && it.page == 0 }?.let { put(it.key, firstShape) }
    } }
    val failed = remember(reader, crop) { mutableStateMapOf<String, Boolean>() }
    val attempts = remember(reader, crop) { mutableStateMapOf<String, Int>() }
    val painted = remember(reader, crop) { mutableStateMapOf<String, Boolean>() }
    val views = remember(reader, crop) { mutableMapOf<String, SourcePageView>() }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = start.first)
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var currentKey by remember(reader) { mutableStateOf(pageIds[start.first]) }
    var counterKey by remember(reader) { mutableStateOf(currentKey) }
    val currentPage = pageIndices[currentKey] ?: 0
    val counterPage = pageIndices[counterKey] ?: currentPage
    var currentFraction by remember(reader) { mutableDoubleStateOf(start.second) }
    var zoom by remember(reader) { mutableDoubleStateOf(1.0) }
    var horizontal by remember(reader) { mutableDoubleStateOf(0.0) }
    var prepared by remember(reader) { mutableStateOf(false) }
    var pinching by remember(reader) { mutableStateOf(false) }
    var pinchScale by remember(reader) { mutableFloatStateOf(1f) }
    var pinchX by remember(reader) { mutableFloatStateOf(0f) }
    var pinchY by remember(reader) { mutableFloatStateOf(0f) }
    var pendingAnchor by remember(reader) { mutableStateOf<Pair<String, SourceStripAnchor>?>(null) }
    var crossing by remember(reader) { mutableStateOf(false) }
    val blocked = paused || crossing
    val currentPaused by rememberUpdatedState(paused)
    val currentPosition by rememberUpdatedState(onPosition)
    val currentCursor by rememberUpdatedState(onCursor)
    val fitted = remember(preferences) { preferences.widthFitted() }
    val density = LocalDensity.current
    val ready = list.layoutInfo.visibleItemsInfo.isNotEmpty() && list.layoutInfo.visibleItemsInfo.all { painted[it.key as? String] == true }
    SideEffect {
        shapes.keys.retainAll(pageIndices.keys); attempts.keys.retainAll(pageIndices.keys)
        painted.keys.removeAll { it.substringBefore(':') !in pageIndices }
        failed.keys.removeAll { key -> key.removePrefix("page:").substringBefore(':') !in pageIndices }
    }
    val background = when (preferences.text("mangaBackground")) {
        "white" -> Color.White; "gray" -> Color(0xFF121212); "system" -> MaterialTheme.colorScheme.background; else -> Color.Black
    }.toArgb()
    fun window(step: Int) {
        if (!blocked && prepared) scope.launch { list.animateScrollBy(step * list.layoutInfo.viewportSize.height * .85f) }
    }
    fun action(action: ReaderTapAction) {
        when (action) {
            ReaderTapAction.nextPage, ReaderTapAction.scrollDown -> window(1)
            ReaderTapAction.prevPage, ReaderTapAction.scrollUp -> window(-1)
            else -> onAction(action)
        }
    }
    Column(modifier.background(Color(background))) {
        ReaderAutoScrollControl(preferences, autoScroll, blocked || pinching || !prepared || !ready || list.isScrollInProgress,
            paged = false, showButton = controlsVisible) { step ->
            if (!list.canScrollForward) false else { list.scrollBy(step.pixels * density.density); true }
        }
        if (!blocked && prepared) ReaderVolumeKeys(preferences, ::window)
        if (preparing) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (preparationFailed) MidnightQuietAction("Retry next chapter", { strip?.prepare(snapshot.pages[counterPage], retry = true) }, enabled = !blocked)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            if (width <= 0 || height <= 0) return@BoxWithConstraints
            val known = pageIds.mapIndexedNotNull { index, key -> shapes[key]?.let { index to it } }.toMap()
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
                val source = latestSources.getValue(key)
                val shape = shapes.getValue(key)
                val pageHeight = shape.content.height * width.toDouble() * zoom / shape.content.width
                val tiled = pageHeight > height * 2.0
                // Shared caches and evicted frame leases need separate transition headroom.
                val budget = if (tiled) maxOf(4, allowance / 12) else layout.bitmapBudget(allowance, minOf(height.toDouble(), pageHeight).toInt().coerceAtLeast(1))
                SourceTiledPage.open(source.reader.loadPage(source.page, allowBrowser = true), budget, openRegion = { if (tiled) SourceTileDecoder.open(it) else null })
            } }
            DisposableEffect(pages) { onDispose { pages.close() } }
            val restore = remember(reader, crop, width, height, zoom) { currentKey to currentFraction }
            val restorePage = pageIndices[restore.first] ?: currentPage
            var restored by remember(reader, crop, width, height, zoom) { mutableStateOf(false) }
            val latestLayout by rememberUpdatedState(layout)
            fun translationPage(index: Int): ReaderTranslationPage? {
                val source = snapshot.pages.getOrNull(index) ?: return null
                val shape = shapes[source.key] ?: return null
                val visibleBands = list.layoutInfo.visibleItemsInfo.filter {
                    it.index in 0 until layout.size && layout.band(it.index).page == index && painted[layout.band(it.index).key] == true
                }
                if (visibleBands.isEmpty()) return null
                val revisions = visibleBands.map { views[layout.band(it.index).key]?.translationRevision() }.distinct()
                val revision = revisions.singleOrNull() ?: return null
                val top = visibleBands.minOf { item ->
                    val content = layout.band(item.index).content ?: return null
                    content.top + maxOf(0, list.layoutInfo.viewportStartOffset - item.offset).toDouble() * content.height / item.size.coerceAtLeast(1)
                }
                val bottom = visibleBands.maxOf { item ->
                    val content = layout.band(item.index).content ?: return null
                    content.top + minOf(item.size, list.layoutInfo.viewportEndOffset - item.offset).toDouble() * content.height / item.size.coerceAtLeast(1)
                }
                val scale = shape.content.width / (width * zoom)
                val crop = readingTranslationCrop(shape.content, shape.content.left + horizontal * scale, top,
                    shape.content.left + (horizontal + width) * scale, bottom) ?: return null
                return ReaderTranslationPage(reader, source.reader, source.page, crop, revision, width * zoom / shape.content.width)
            }
            SideEffect {
                onTranslationPage { translationPage(counterPage) }
                val pixels = list.layoutInfo.visibleItemsInfo.filter { it.index in 0 until layout.size && painted[layout.band(it.index).key] == true }
                    .groupBy { layout.band(it.index).page }.mapValues { (_, bands) -> bands.sumOf { item ->
                        maxOf(0, minOf(list.layoutInfo.viewportEndOffset, item.offset + item.size) - maxOf(list.layoutInfo.viewportStartOffset, item.offset))
                    } }
                onTranslationViewports((listOf(counterPage) + pixels.keys.sortedByDescending { pixels[it] }).distinct().take(2).mapNotNull(::translationPage))
            }
            val latestRestored by rememberUpdatedState(restored)
            SideEffect { prepared = restored }
            val visible = list.layoutInfo.visibleItemsInfo.map { it.index }.toSet()
            LaunchedEffect(reader, crop, restore, attempts[restore.first], paused) {
                val page = restorePage
                val key = pageIds[page]
                if (!paused && shapes[key] == null) try {
                    val source = snapshot.pages[page]
                    shapes[key] = source.reader.stripShape(source.page, crop, allowBrowser = true); failed.remove("page:$key")
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (required: SourceBrowserActionRequired) {
                    failed["page:$key"] = true
                    val source = snapshot.pages[page]
                    onVerification(source.reader, source.page, restore.second, required.request)
                }
                catch (_: Exception) { failed["page:$key"] = true }
            }
            LaunchedEffect(reader, snapshot, crop, currentKey, restored, paused, ready, preferences.number("preloadCount")) {
                if (restored && !paused && ready) {
                    val count = preferences.preloadCount(conservative)
                    for (next in currentPage + 1..minOf(pageIds.lastIndex, currentPage + count)) try {
                        val source = snapshot.pages[next]
                        if (shapes[pageIds[next]] == null) shapes[pageIds[next]] = source.reader.stripShape(source.page, crop)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { break } // A visible page retains its own retry.
                }
            }
            LaunchedEffect(snapshot, currentKey, counterKey, restored, paused, ready, pinching) {
                if (restored && !paused && ready && !pinching) strip?.prepare(snapshot.pages[counterPage])
            }
            LaunchedEffect(layout, restored, pendingAnchor) {
                val anchor = pendingAnchor?.let { (key, point) -> pageIndices[key]?.let { point.copy(page = it) } }
                if ((!restored || anchor != null) && known[anchor?.page ?: restorePage] != null) {
                    val (index, offset) = anchor?.let(layout::itemAtSource) ?: layout.itemFor(restorePage, restore.second)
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
                            val source = snapshot.pages[band.page]
                            val visiblePixels = items.filter { painted[it.key as? String] == true }.associate { item ->
                                item.index to maxOf(0, minOf(list.layoutInfo.viewportEndOffset, item.offset + layout.band(item.index).height) -
                                    maxOf(list.layoutInfo.viewportStartOffset, item.offset))
                            }
                            val end = items.lastOrNull { item ->
                                val candidate = layout.band(item.index)
                                val owner = snapshot.pages[candidate.page]
                                owner.reader === source.reader && owner.page == owner.reader.pageCount - 1 && candidate.last &&
                                    item.offset + item.size <= list.layoutInfo.viewportEndOffset && painted[candidate.key] == true
                            }?.let { layout.band(it.index).page }
                            val fraction = layout.fractionAt(first.index, list.firstVisibleItemScrollOffset)
                            StripPosition(band.page, fraction, layout.mostVisiblePage(visiblePixels) ?: band.page, end ?: band.page, if (end != null) 1.0 else fraction)
                        }
                    }
                }.collect { position -> if (position != null) {
                    val source = snapshot.pages[position.savedPage]
                    val cursor = snapshot.pages[position.cursor]
                    val displayed = snapshot.pages[position.counter]
                    currentKey = cursor.key; currentFraction = position.fraction; counterKey = displayed.key
                    onTranslationCounter(displayed.reader, displayed.page)
                    strip?.visible(cursor, position.fraction)
                    try {
                        crossing = strip != null && strip.active.value !== source.reader
                        if (strip == null || strip.follow(source, displayed)) {
                            currentCursor(cursor.reader, cursor.page, position.fraction)
                            currentPosition(source.reader, source.page, position.savedFraction)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* The owning save/source path exposes recovery without accepting the new chapter's mark. */ }
                    finally { crossing = false }
                } }
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            LazyColumn(state = list, userScrollEnabled = !blocked && restored && !pinching,
                modifier = Modifier.fillMaxSize().clipToBounds().graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f); scaleX = pinchScale; scaleY = pinchScale; translationX = pinchX; translationY = pinchY
                    }.focusRequester(focus).focusHighlight()
                    .readerTapInput(preferences, scroll = true, rtl = false, enabled = !blocked && restored, onAction = ::action)
                    .pointerInput(blocked, width, height) {
                        if (blocked) return@pointerInput
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            if (!latestRestored) return@awaitEachGesture
                            var anchor: SourceStripAnchor? = null
                            var anchorKey: String? = null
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
                                            anchorKey = anchor?.let { latestIds[it.page] }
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
                                pendingAnchor = anchor?.let { point -> anchorKey?.let { it to point.copy(screenY = endY.toDouble()) } }
                                zoom = next
                            }
                            } finally { pinching = false; pinchScale = 1f; pinchX = 0f; pinchY = 0f }
                        }
                    }.onPreviewKeyEvent { event ->
                        if (!blocked && event.type == KeyEventType.KeyDown) when (event.key) {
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
                    val source = snapshot.pages[band.page]
                    val attempt = attempts[pageKey] ?: 0
                    LaunchedEffect(pageKey, crop, attempt, index in visible, paused) {
                        if (!paused && pageKey != restore.first && index in visible && shapes[pageKey] == null) try {
                            shapes[pageKey] = source.reader.stripShape(source.page, crop, allowBrowser = true); failed.remove("page:$pageKey")
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (required: SourceBrowserActionRequired) {
                            failed["page:$pageKey"] = true
                            val cursor = strip?.viewport
                            val fraction = cursor?.takeIf { it.reader === source.reader && it.page == source.page }?.fraction ?: 0.0
                            onVerification(source.reader, source.page, fraction, required.request)
                        }
                        catch (_: Exception) { failed["page:$pageKey"] = true }
                    }
                    Box(Modifier.fillMaxWidth().height(with(density) { band.height.toDp() }).clipToBounds()) {
                        if (failed[band.key] == true || failed["page:$pageKey"] == true) Column(Modifier.align(Alignment.Center)) {
                            MidnightInlineNotice("Page ${source.page + 1} could not be loaded.")
                            MidnightQuietAction("Retry page", {
                                failed.remove(band.key); failed.remove("page:$pageKey"); attempts[pageKey] = attempt + 1
                            })
                        } else if (band.content != null && !paused && restored && index in visible) key(band.content, width, height, zoom, attempt) {
                            AndroidView(modifier = Modifier.wrapContentSize(Alignment.TopStart, unbounded = true)
                                .requiredWidth(with(density) { (width * zoom).toFloat().toDp() }).fillMaxHeight()
                                .graphicsLayer { translationX = -horizontal.toFloat() }, factory = { context ->
                                SourcePageView(context, open = { _, _ -> pages.acquire(pageKey) }, verify = { source.reader.verifyPage(source.page) }, initialFraction = 0.0,
                                    verification = { required ->
                                        val cursor = strip?.viewport
                                        val fraction = cursor?.takeIf { it.reader === source.reader && it.page == source.page }?.fraction ?: 0.0
                                        onVerification(source.reader, source.page, fraction, required.request)
                                    },
                                    position = { painted[band.key] = true }, turn = { false }, failed = { failed[band.key] = true; painted.remove(band.key) },
                                    initialPreferences = fitted, loading = { if (it) painted.remove(band.key) }, contentOverride = band.content
                                ).also { views[band.key] = it; it.isEnabled = false; it.isFocusable = false; it.contentDescription = "Page ${source.page + 1}" }
                            }, update = {
                                it.configure(fitted, background)
                                val match = translations.firstOrNull { value -> value.translation.page.owner === source.reader && value.translation.page.page == source.page }
                                it.showTranslation(match?.overlay, match?.translation?.page?.revision)
                            }, onRelease = {
                                if (views[band.key] === it) { views.remove(band.key); painted.remove(band.key) }
                                it.dispose()
                            })
                        }
                        if (painted[band.key] != true && failed[band.key] != true && failed["page:$pageKey"] != true)
                            CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                    if (band.last && band.page < pageIds.lastIndex) Spacer(Modifier.height(preferences.number("webtoonPageGap").dp))
                }
            }
            }
        }
        if (controlsVisible) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val counter = snapshot.pages[counterPage]
            if (preferences.flag("showPageNumber")) Text("${counter.page + 1} / ${counter.reader.pageCount}")
            MidnightQuietAction("Zoom out", { zoom = maxOf(1.0, zoom / 1.5) }, enabled = !blocked && zoom > 1.0)
            MidnightQuietAction("Fit width", { zoom = 1.0; horizontal = 0.0 }, enabled = !blocked)
            MidnightQuietAction("Zoom in", { zoom = minOf(4.0, zoom * 1.5) }, enabled = !blocked && zoom < 4.0)
        }
    }
}
