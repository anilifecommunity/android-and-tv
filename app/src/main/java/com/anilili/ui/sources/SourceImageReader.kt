package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import com.anilili.R
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.*
import com.anilili.data.AppGraph
import com.anilili.data.device.hasConservativeMemoryBudget
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.CompiledBrowserRequest
import com.anilili.data.reading.*
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt

internal fun sourceImageOpeningPosition(reader: SourceImageReaderState): Pair<Int, Double> {
    val cursor = reader.strip?.viewport
    return if (cursor != null && cursor.reader === reader) cursor.page to cursor.fraction else reader.page to reader.fraction
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceImageReader(reader: SourceImageReaderState, chapters: List<SourceMediaUnit>, busy: Boolean, message: String?,
    onPosition: (SourceMediaUnit, Int, Double) -> Unit, flush: suspend () -> Unit,
    onRead: (SourceMediaUnit, Boolean, SourceImageCursor?) -> Unit, onClose: () -> Unit, onRetrySave: () -> Unit, onLeaveUnsaved: (() -> Unit)?,
    onVerification: (SourceImageReaderState, Int, Double, CompiledBrowserRequest) -> Unit = { _, _, _, _ -> }) {
    val stripActive = reader.strip?.active?.collectAsState()?.value ?: reader
    // Scroll frames update this holder without recomposing the whole parent for adjacent pages.
    val viewport = remember(reader) { arrayOfNulls<SourceImageCursor>(1) }
    val opening = remember(reader) { sourceImageOpeningPosition(reader) }
    var page by remember(reader) { mutableIntStateOf(opening.first) }
    var fraction by remember(reader) { mutableDoubleStateOf(opening.second) }
    var retry by remember(reader) { mutableIntStateOf(0) }
    val views = remember(reader) { mutableMapOf<Int, SourcePageView>() }
    var translationFocusPage by remember(reader) { mutableIntStateOf(opening.first) }
    var error by remember(reader) { mutableStateOf(false) }
    var turning by remember(reader) { mutableStateOf(false) }
    var preferencesAttempt by remember(reader) { mutableIntStateOf(0) }
    var settingsOpen by remember(reader) { mutableStateOf(false) }
    var controlsVisible by remember(reader) { mutableStateOf(true) }
    var chaptersOpen by remember(reader) { mutableStateOf(false) }
    var translationPage by remember(reader) { mutableStateOf<ReaderTranslationPage?>(null) }
    var translationUnavailable by remember(reader) { mutableStateOf(false) }
    var translated by remember(reader) { mutableStateOf<ReaderPageTranslation?>(null) }
    var presentations by remember(reader) { mutableStateOf<List<ReaderTranslationPresentation>>(emptyList()) }
    var showTranslation by remember(reader) { mutableStateOf(true) }
    var overlayFailed by remember(reader) { mutableStateOf(false) }
    var chapterTranslation by remember(reader) { mutableStateOf<ReaderChapterTranslationQueue?>(null) }
    val chapterState = chapterTranslation?.state?.collectAsState()?.value
    var translationStripCounter by remember(reader) { mutableStateOf<Pair<SourceImageReaderState, Int>?>(null) }
    var translationViewports by remember(reader) { mutableStateOf<List<ReaderTranslationPage>>(emptyList()) }
    val stripTranslationPage = remember(reader) { arrayOfNulls<() -> ReaderTranslationPage?>(1) }
    var presentedPage by remember(reader) { mutableIntStateOf(-1) }
    val autoScroll = remember(reader) { mutableStateOf(false) }
    val (settings, settingsFailed) = readerPreferencesState(reader.unit, preferencesAttempt)
    val preferences = settings?.effective
    val overlayFont = with(LocalDensity.current) { (preferences?.number("translationFontSize") ?: 14.0).toFloat().sp.toPx() }
    val overlayTextColor = (preferences?.text("translationTextColor") ?: "#FFFFFFFF").removePrefix("#").toLong(16).toInt()
    val overlayBackgroundColor = ((preferences?.text("translationBackgroundColor") ?: "#FF000000").removePrefix("#").toLong(16).toInt() and 0x00ffffff) or
        (((preferences?.number("translationBackgroundOpacity") ?: 1.0) * 255).roundToInt() shl 24)
    val images = remember(reader) { SourcePagePrefetch(reader.pageCount, fetch = { reader.loadPage(it, allowBrowser = true) }, verify = reader::verifyPage) }
    DisposableEffect(reader) { onDispose { reader.close() } }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    val conservative = hasConservativeMemoryBudget(LocalView.current.context)
    LaunchedEffect(images, lifecycle, preferences?.number("preloadCount")) {
        lifecycle?.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                snapshotFlow { presentedPage }.collectLatest { shown ->
                    if (shown >= 0) try { withContext(Dispatchers.IO) {
                        val count = preferences?.preloadCount(conservative) ?: 1
                        for (next in shown + 1..minOf(reader.pageCount - 1, shown + count)) {
                            reader.verifyPage(next)
                            reader.loadPage(next).use { reader.verifyPage(next) }
                        }
                    } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Read-ahead is best effort; opening the page retains its normal retry. */ }
                }
            } finally { images.clear() }
        }
    }
    var firstShape by remember(reader) { mutableStateOf<SourceStripShape?>(null) }
    var firstMeasured by remember(reader) { mutableStateOf(false) }
    val detect = preferences?.flag("autoWebtoon") == true && settings?.modeOverride == null && preferences.text("readingMode") in setOf("ltr", "rtl")
    LaunchedEffect(reader, detect, busy, settingsOpen, chaptersOpen) {
        if (detect && !firstMeasured && !busy && !settingsOpen && !chaptersOpen && reader.pageCount > 0) try {
            firstShape = reader.stripShape(0, false); firstMeasured = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { firstMeasured = true }
    }
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val mode = settings?.let { readerImageMode(it, firstShape?.width ?: 0, firstShape?.height ?: 0) } ?: "ltr"
    val continuous = mode in setOf("vertical", "webtoon")
    val cursor = reader.strip?.viewport ?: viewport[0]
    val active = if (continuous) stripActive else cursor?.reader ?: reader
    val handoff = cursor?.takeIf { !continuous && it.reader !== reader }
    val changingChapter = handoff != null
    LaunchedEffect(mode, handoff, busy, settingsOpen, message, preferences != null) {
        if (handoff != null && preferences != null && !busy && !settingsOpen && message == null)
            onRead(handoff.reader.unit, handoff.reader.preview, handoff)
    }
    LaunchedEffect(mode) { if (mode in setOf("vertical", "webtoon")) { presentedPage = -1; images.clear() } }
    val spreads = remember(reader, preferences?.flag("doublePageLandscape"), landscape, mode) {
        if (preferences?.flag("doublePageLandscape") == true && landscape && mode in setOf("ltr", "rtl"))
            readerPageSpreads(reader.pageCount, mode == "rtl") else null
    }
    val visiblePages = spreads?.firstOrNull { page in it } ?: listOf(page)
    val loads = remember(reader, visiblePages, retry) { mutableStateMapOf<Int, Boolean>().apply { visiblePages.forEach { put(it, true) } } }
    val touches = remember(reader, visiblePages, retry) { mutableStateMapOf<Int, Boolean>() }
    val positions = remember(reader, visiblePages, retry) { mutableStateMapOf<Int, Double>() }
    val ready = remember(reader, visiblePages, retry) { mutableStateMapOf<Int, Boolean>() }
    val pageLoading = loads.values.any { it }
    val touching = touches.values.any { it }
    val background = when (preferences?.text("mangaBackground")) {
        "white" -> Color.White
        "gray" -> Color(0xFF121212)
        "system" -> MaterialTheme.colorScheme.background
        else -> Color.Black
    }.toArgb()
    val scope = rememberCoroutineScope()
    val translationService = remember(reader) { ReadingPageTranslationService(scope) }
    DisposableEffect(translationService) { onDispose { translationService.close() } }
    DisposableEffect(reader) { onDispose { chapterTranslation?.close() } }
    fun pagedTranslationPage(selected: Int): ReaderTranslationPage? {
        val view = views[selected]
        return view?.translationCrop()?.let { crop -> view.translationRevision()?.let { ReaderTranslationPage(reader, reader, selected, crop, it, view.translationScale() ?: 1.0) } }
    }
    fun currentTranslationPage(): ReaderTranslationPage? = if (mode in setOf("vertical", "webtoon")) stripTranslationPage[0]?.invoke()
        else pagedTranslationPage(translationFocusPage.takeIf { it in visiblePages } ?: page)
    LaunchedEffect(chapterTranslation, chapterState?.revision, page, translationFocusPage, translationStripCounter, ready.toMap(), mode) {
        val queue = chapterTranslation ?: return@LaunchedEffect
        val current = currentTranslationPage() ?: return@LaunchedEffect
        if (current.owner !== queue.owner) return@LaunchedEffect
        val result = queue.result(current.page)?.takeIf { it.page.pageId == current.pageId } ?: return@LaunchedEffect
        if (translated?.result !== result.result || translated?.page?.pageId != current.pageId || translated?.page?.displayScale != current.displayScale)
            translated = ReaderPageTranslation(current, result.key, result.result)
    }
    val visibleTranslationPages = if (mode in setOf("vertical", "webtoon")) translationViewports else visiblePages.mapNotNull(::pagedTranslationPage)
    val overlayInputs = readerVisibleTranslations(visibleTranslationPages, chapterTranslation, translated)
    LaunchedEffect(overlayInputs.map { Triple(it.result, it.page.pageId, it.page.displayScale) }, overlayFont, overlayTextColor, overlayBackgroundColor) {
        presentations = emptyList(); overlayFailed = false
        val prepared = mutableListOf<ReaderTranslationPresentation>()
        for (value in overlayInputs) try {
            value.page.verify()
            val size = (overlayFont / value.page.displayScale * ReadingTranslationOverlay.PLANE / value.result.width).toFloat().coerceIn(1f, 4096f)
            val layout = withContext(Dispatchers.Default) { ReadingTranslationOverlay.build(value.result, size, overlayTextColor, overlayBackgroundColor) }
            value.page.verify(); prepared += ReaderTranslationPresentation(value, layout)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: OutOfMemoryError) { overlayFailed = true; break }
        catch (_: Exception) { overlayFailed = true }
        presentations = prepared
    }
    val currentPosition by rememberUpdatedState(onPosition)
    val currentBusy by rememberUpdatedState(busy)
    fun target(step: Int) = if (spreads == null) (page + step).takeIf { it in 0 until reader.pageCount }
        else readerSpreadTurn(spreads, page, step)
    fun turn(step: Int): Boolean {
        val nextPage = target(step) ?: return false
        if (currentBusy || turning) return false
        turning = true
        views.values.forEach { it.pause() }
        scope.launch {
            try {
                flush()
                reader.strip?.rememberViewport(reader, nextPage, 0.0)
                page = nextPage; fraction = 0.0; error = false
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true; retry++ }
            finally { turning = false }
        }
        return true
    }
    fun tapAction(action: ReaderTapAction) {
        if (currentBusy || turning || settingsOpen || chaptersOpen || translationPage != null) return
        when (action) {
            ReaderTapAction.toggleMenu -> controlsVisible = !controlsVisible
            ReaderTapAction.prevChapter -> active.previous?.takeIf { it.unavailable == null }?.let { onRead(it, reader.preview, null) }
            ReaderTapAction.nextChapter -> active.next?.takeIf { it.unavailable == null }?.let { onRead(it, reader.preview, null) }
            else -> Unit
        }
    }
    MidnightPage(onDismiss = onClose) {
        com.anilili.ui.components.IncognitoNotice()
        if (preferences != null) ReaderComfort(preferences)
        if (preferences != null && !continuous && !changingChapter && !busy && translationPage == null && reader.pageCount > 0) ReaderVolumeKeys(preferences) { turn(it) }
        if (controlsVisible) {
            Text(active.unit.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text((if (reader.preview) "Preview · " else "") + active.chapterLabel, style = MaterialTheme.typography.labelLarge)
        } else MidnightQuietAction("Show controls", { controlsVisible = true })
        if (reader.preview) MidnightInlineNotice("Preview: reading progress is not saved.")
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (turning) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { MidnightInlineNotice(it) }
        onLeaveUnsaved?.let { ReaderUnsavedExit(!busy, onRetrySave, it) }
        if (preferences == null) {
            if (settingsFailed) {
                MidnightInlineNotice("Reader settings could not be loaded.")
                MidnightQuietAction("Retry settings", { preferencesAttempt++ })
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.weight(1f))
        } else if (detect && !firstMeasured && reader.pageCount > 0) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.weight(1f))
        } else if (!busy && reader.pageCount == 0) {
            Text("This chapter has no readable pages.")
            MidnightQuietAction("Retry chapter", { onRead(reader.unit, reader.preview, null) })
            Spacer(Modifier.weight(1f))
        } else if (changingChapter) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.weight(1f))
        } else if (reader.pageCount > 0 && mode in setOf("vertical", "webtoon")) {
            SourceContinuousPages(reader, preferences, busy || turning || settingsOpen || chaptersOpen || translationPage != null || message != null,
                controlsVisible, autoScroll, ::tapAction, { settingsOpen = true }, Modifier.weight(1f).fillMaxWidth(), firstShape = firstShape,
                initialPage = page, initialFraction = fraction,
                onVerification = onVerification,
                translations = if (showTranslation) presentations else emptyList(),
                onTranslationCounter = { owner, number -> translationStripCounter = owner to number },
                onTranslationViewports = { current ->
                    if (current.map { Triple(it.owner, it.pageId, it.displayScale) } != translationViewports.map { Triple(it.owner, it.pageId, it.displayScale) })
                        translationViewports = current
                },
                onTranslationPage = { stripTranslationPage[0] = it },
                onCursor = { chapter, realPage, position ->
                    if (reader.strip == null) viewport[0] = SourceImageCursor(chapter, realPage, position)
                    if (chapter === reader) { page = realPage; fraction = position }
                }) { chapter, realPage, position ->
                currentPosition(chapter.unit, realPage, position)
            }
        } else if (reader.pageCount > 0) {
            key(reader, visiblePages, retry) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(Modifier.fillMaxSize()) {
                for (selectedPage in visiblePages) key(selectedPage) {
                AndroidView(modifier = Modifier.weight(1f).fillMaxHeight(), factory = { context ->
                    SourcePageView(context, open = { width, height ->
                        val budget = sourceTileMemoryBudget(Runtime.getRuntime().maxMemory(), AppGraph.isTv,
                            hasConservativeMemoryBudget(context), width, height, slots = visiblePages.size)
                        SourceTiledPage.open(images.load(selectedPage), budget)
                    }, verify = { reader.verifyPage(selectedPage) },
                        initialFraction = if (selectedPage == page) fraction else 0.0,
                        position = { next ->
                            positions[selectedPage] = next
                            if (!currentBusy && !turning) readerSpreadPosition(visiblePages, positions)?.let { (realPage, position) ->
                                page = realPage; fraction = position; currentPosition(reader.unit, realPage, position)
                                reader.strip?.rememberViewport(reader, realPage, position)
                            }
                        },
                        turn = ::turn, failed = { error = true; positions.remove(selectedPage); ready.remove(selectedPage) }, initialPreferences = preferences,
                        loading = {
                            loads[selectedPage] = it
                            if (it) { positions.remove(selectedPage); ready.remove(selectedPage); presentedPage = -1 }
                        },
                        ready = {
                            ready[selectedPage] = true
                            if (visiblePages.all { ready[it] == true }) presentedPage = visiblePages.maxOrNull() ?: selectedPage
                        }, touching = { touches[selectedPage] = it },
                        menu = { if (!currentBusy) settingsOpen = true }, action = ::tapAction,
                        crossPage = { right -> readerSpreadNeighbor(visiblePages, selectedPage, right)?.let { views[it]?.requestFocus() } == true },
                        focused = { translationFocusPage = selectedPage },
                        verification = { onVerification(reader, selectedPage, if (selectedPage == page) fraction else 0.0, it.request) }
                    ).also { views[selectedPage] = it }
                }, update = {
                    val enabled = !busy && !turning && translationPage == null
                    val resumed = enabled && !it.isEnabled
                    it.isEnabled = enabled; it.configure(preferences, background)
                    val match = presentations.firstOrNull { value -> showTranslation && value.translation.page.owner === reader && value.translation.page.page == selectedPage }
                    it.showTranslation(match?.overlay, match?.translation?.page?.revision)
                    if (resumed && selectedPage == (translationFocusPage.takeIf { it in visiblePages } ?: page)) it.requestFocus()
                },
                    onRelease = { released -> if (views[selectedPage] === released) views.remove(selectedPage); released.dispose() })
                }
                }
                }
                if (pageLoading) CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
            }
            if (error) {
                MidnightInlineNotice("The page or saved position is unavailable. Check storage and connection, then retry.")
                MidnightQuietAction("Retry page", { error = false; retry++ })
            }
            if (controlsVisible) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MidnightQuietAction("Previous page", { turn(-1) }, enabled = !busy && !turning && target(-1) != null)
                if (preferences.flag("showPageNumber")) Text((if (visiblePages.size == 2) "${visiblePages.minOrNull()!! + 1}–${visiblePages.maxOrNull()!! + 1}" else "${page + 1}") + " / ${reader.pageCount}")
                MidnightQuietAction("Next page", { turn(1) }, enabled = !busy && !turning && target(1) != null)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                key(page, retry) {
                    ReaderAutoScrollControl(preferences, autoScroll, busy || turning || pageLoading || touching || error || message != null || settingsOpen || chaptersOpen || translationPage != null,
                        paged = true, showButton = controlsVisible) {
                        if (currentBusy || turning || pageLoading || touching || error || settingsOpen || chaptersOpen) true else turn(1)
                    }
                }
                if (controlsVisible) {
                    val both = if (visiblePages.size == 2) " both pages" else ""
                    MidnightQuietAction("Fit width$both", { views.values.forEach { it.fit(true) } }, enabled = !busy && !turning)
                    MidnightQuietAction("Fit page$both", { views.values.forEach { it.fit(false) } }, enabled = !busy && !turning)
                    MidnightQuietAction("Zoom out$both", { views.values.forEach { it.zoom(1 / 1.5) } }, enabled = !busy && !turning)
                    MidnightQuietAction("Zoom in$both", { views.values.forEach { it.zoom(1.5) } }, enabled = !busy && !turning)
                }
            }
        } else Spacer(Modifier.weight(1f))
        if (controlsVisible) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MidnightQuietAction("Previous chapter", { active.previous?.let { onRead(it, reader.preview, null) } }, enabled = !busy && active.previous?.unavailable == null && active.previous != null)
            MidnightQuietAction("Next chapter", { active.next?.let { onRead(it, reader.preview, null) } }, enabled = !busy && active.next?.unavailable == null && active.next != null)
            MidnightQuietAction("Choose chapter", { chaptersOpen = true }, enabled = !busy && chapters.isNotEmpty())
            MidnightQuietAction("Back to chapters", onClose)
            MidnightQuietAction("Reader settings", { settingsOpen = true }, enabled = !busy && settings != null)
            MidnightQuietAction("Translate visible page", {
                autoScroll.value = false
                translationPage = currentTranslationPage()
                translationUnavailable = translationPage == null
            }, enabled = !busy && !turning && reader.pageCount > 0)
            if (translated != null) {
                MidnightQuietAction(if (showTranslation) "Show original" else "Show translated page", { showTranslation = !showTranslation })
                MidnightQuietAction("Read translation text", { translated?.let { translationPage = it.page } })
            }
        }
        if (translationUnavailable) MidnightInlineNotice("Wait for the visible page to finish loading, then retry translation.")
        if (overlayFailed) MidnightInlineNotice("The overlay could not be prepared. Full translation text remains available.")
        chapterState?.let { state ->
            Text("Chapter translation: ${state.completed}/${state.total} complete · ${state.retained} retained · ${state.failed} failed", style = MaterialTheme.typography.labelMedium)
            if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MidnightQuietAction(if (state.stopRequested) "Stopping after this page…" else "Stop after this page", { chapterTranslation?.requestStop() }, enabled = state.running && !state.stopRequested)
                MidnightQuietAction("Continue chapter", { chapterTranslation?.let { queue ->
                    queue.start(currentTranslationPage()?.takeIf { it.owner === queue.owner }?.page ?: 0)
                } }, enabled = !state.running && state.completed < state.total)
                MidnightQuietAction("Retry failed pages", { chapterTranslation?.retryFailed() }, enabled = !state.running && state.failed > 0)
                MidnightQuietAction("Clear retained chapter results", { if (chapterTranslation?.releaseResults() == true) translated = null }, enabled = !state.running && state.retained > 0)
                MidnightQuietAction(if (showTranslation) "Show original pages" else "Show chapter translations", { showTranslation = !showTranslation })
                if (!controlsVisible) MidnightQuietAction("Show reader controls", { controlsVisible = true })
            }
            state.issue?.let { issue -> MidnightInlineNotice(when (issue) {
                ReaderChapterTranslationIssue.MEMORY_LIMIT -> "Chapter translation paused to protect memory. Clear retained results if needed before continuing; completed pages are not requested again."
                ReaderChapterTranslationIssue.PROVIDER_ATTENTION -> "The provider or models need attention. Check translation settings, then explicitly retry or continue."
                ReaderChapterTranslationIssue.READER_RETIRED -> "The chapter, source or account changed. Reopen the chapter before translating again."
            }) }
        }
        if (showTranslation && presentations.any { it.translation.google })
            Image(painterResource(R.drawable.google_translate_attribution), "Powered by Google Translate", Modifier.width(264.dp).height(24.dp))
    }
    if (settingsOpen && settings != null) ReaderSettingsDialog(active.unit, settings, onClose = { settingsOpen = false })
    if (chaptersOpen) ReaderChapterPicker(chapters, active.unit, { chaptersOpen = false; onRead(it, reader.preview, null) }, { chaptersOpen = false })
    translationPage?.let { target -> ReaderTranslationDialog(target, translationService,
        preferences = preferences ?: ReaderPreferences(),
        saved = translated?.takeIf { it.page.pageId == target.pageId && it.page.crop == target.crop }, onApply = {
            translated = it; showTranslation = true; translationPage = null
        }, onReset = {
            chapterTranslation?.close(); chapterTranslation = null; translated = null
        }, onStartChapter = { configuration, nativeConsent, onlineConsent ->
            if (!nativeConsent) throw ReadingTranslationException("recognition_consent_required")
            if (configuration.engine == ReadingTranslationEngine.ONLINE && !onlineConsent) throw ReadingTranslationException("online_consent_required")
            target.verify()
            val status = AppGraph.readingTranslation.modelStatus(configuration.source, configuration.target, configuration.engine)
            if (!status.ready(configuration.engine)) throw ReadingTranslationException(if (!status.ocrReady) "ocr_model_missing" else "translation_model_missing")
            if (configuration.engine == ReadingTranslationEngine.ONLINE && configuration.provider != ReadingOnlineTranslationProvider.GOOGLE &&
                !withContext(Dispatchers.IO) { AppGraph.readingOnlineTranslation.credentials.isConfigured(configuration.provider) }) throw ReadingTranslationException("missing_api_key")
            target.verify()
            chapterTranslation?.close()
            lateinit var queue: ReaderChapterTranslationQueue
            queue = ReaderChapterTranslationQueue(scope, target.owner, translate = { index ->
                translateReaderChapterPage(reader, target.owner, index, configuration, queue.translations, nativeConsent, onlineConsent)
            }, verify = { verifyReaderTranslationPage(reader, target.owner, target.page) })
            chapterTranslation = queue; translated = null; showTranslation = true; autoScroll.value = false
            queue.start(target.page); translationPage = null
        }) {
        translationService.invalidate(); translationPage = null
    } }
}
