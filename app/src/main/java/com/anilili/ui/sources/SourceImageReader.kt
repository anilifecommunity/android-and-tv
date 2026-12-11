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
import androidx.lifecycle.*
import com.anilili.data.AppGraph
import com.anilili.data.device.hasConservativeMemoryBudget
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.reading.*
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceImageReader(reader: SourceImageReaderState, chapters: List<SourceMediaUnit>, busy: Boolean, message: String?,
    onPosition: (SourceMediaUnit, Int, Double) -> Unit, flush: suspend () -> Unit,
    onRead: (SourceMediaUnit, Boolean) -> Unit, onClose: () -> Unit, onRetrySave: () -> Unit, onLeaveUnsaved: (() -> Unit)?) {
    var page by remember(reader) { mutableIntStateOf(reader.page) }
    var fraction by remember(reader) { mutableDoubleStateOf(reader.fraction) }
    var retry by remember(reader) { mutableIntStateOf(0) }
    var view by remember(reader) { mutableStateOf<SourcePageView?>(null) }
    var error by remember(reader) { mutableStateOf(false) }
    var turning by remember(reader) { mutableStateOf(false) }
    var preferencesAttempt by remember(reader) { mutableIntStateOf(0) }
    var settingsOpen by remember(reader) { mutableStateOf(false) }
    var controlsVisible by remember(reader) { mutableStateOf(true) }
    var chaptersOpen by remember(reader) { mutableStateOf(false) }
    var presentedPage by remember(reader) { mutableIntStateOf(-1) }
    val autoScroll = remember(reader) { mutableStateOf(false) }
    var touching by remember(reader, page, retry) { mutableStateOf(false) }
    var pageLoading by remember(reader, page, retry) { mutableStateOf(true) }
    val images = remember(reader) { SourcePagePrefetch(reader.pages.size,
        fetch = { AppGraph.sourceImages.load(reader.pages[it]) },
        verify = { AppGraph.sourceSessions.requireCurrent(requireNotNull(reader.pages[it].authority)) }) }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    LaunchedEffect(images, lifecycle) {
        lifecycle?.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                snapshotFlow { presentedPage }.collectLatest { shown ->
                    if (shown >= 0) try { withContext(Dispatchers.IO) { images.prefetch(shown + 1) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Read-ahead is best effort; opening the page retains its normal retry. */ }
                }
            } finally { images.clear() }
        }
    }
    val (settings, settingsFailed) = readerPreferencesState(reader.unit, preferencesAttempt)
    val preferences = settings?.effective
    val background = when (preferences?.text("mangaBackground")) {
        "white" -> Color.White
        "gray" -> Color(0xFF121212)
        "system" -> MaterialTheme.colorScheme.background
        else -> Color.Black
    }.toArgb()
    val scope = rememberCoroutineScope()
    val currentPosition by rememberUpdatedState(onPosition)
    val currentBusy by rememberUpdatedState(busy)
    fun turn(step: Int): Boolean {
        if (currentBusy || turning || page + step !in reader.pages.indices) return false
        turning = true
        view?.pause()
        scope.launch {
            try {
                flush()
                page += step; fraction = 0.0; error = false
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = true; retry++ }
            finally { turning = false }
        }
        return true
    }
    fun tapAction(action: ReaderTapAction) {
        if (currentBusy || turning || settingsOpen || chaptersOpen) return
        when (action) {
            ReaderTapAction.toggleMenu -> controlsVisible = !controlsVisible
            ReaderTapAction.prevChapter -> reader.previous?.takeIf { it.unavailable == null }?.let { onRead(it, reader.preview) }
            ReaderTapAction.nextChapter -> reader.next?.takeIf { it.unavailable == null }?.let { onRead(it, reader.preview) }
            else -> Unit
        }
    }
    MidnightPage(onDismiss = onClose) {
        if (preferences != null) ReaderComfort(preferences)
        if (preferences != null && !busy && reader.pages.isNotEmpty()) ReaderVolumeKeys(preferences) { turn(it) }
        if (controlsVisible) {
            Text(reader.unit.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text((if (reader.preview) "Preview · " else "") + reader.chapterLabel, style = MaterialTheme.typography.labelLarge)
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
        } else if (!busy && reader.pages.isEmpty()) {
            Text("This chapter has no readable pages.")
            MidnightQuietAction("Retry chapter", { onRead(reader.unit, reader.preview) })
            Spacer(Modifier.weight(1f))
        } else if (reader.pages.isNotEmpty()) {
            key(reader, page, retry) {
                val selected = reader.pages[page]
                val selectedPage = page
                Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                    SourcePageView(context, open = { width, height ->
                        val budget = sourceTileMemoryBudget(Runtime.getRuntime().maxMemory(), AppGraph.isTv,
                            hasConservativeMemoryBudget(context), width, height)
                        SourceTiledPage.open(images.load(selectedPage), budget)
                    }, verify = { AppGraph.sourceSessions.requireCurrent(requireNotNull(selected.authority)) }, initialFraction = fraction,
                        position = { next -> fraction = next; currentPosition(reader.unit, selectedPage, next) },
                        turn = ::turn, failed = { error = true }, initialPreferences = preferences, loading = { pageLoading = it },
                        ready = { presentedPage = selectedPage }, touching = { touching = it },
                        menu = { if (!currentBusy) settingsOpen = true }, action = ::tapAction).also { view = it }
                }, update = {
                    val enabled = !busy && !turning
                    val resumed = enabled && !it.isEnabled
                    it.isEnabled = enabled; it.configure(preferences, background)
                    if (resumed) it.requestFocus()
                },
                    onRelease = { released -> if (view === released) view = null; released.dispose() })
                if (pageLoading) CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
            }
            if (error) {
                MidnightInlineNotice("The page or saved position is unavailable. Check storage and connection, then retry.")
                MidnightQuietAction("Retry page", { error = false; retry++ })
            }
            if (controlsVisible) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MidnightQuietAction("Previous page", { turn(-1) }, enabled = !turning && page > 0)
                Text("${page + 1} / ${reader.pages.size}")
                MidnightQuietAction("Next page", { turn(1) }, enabled = !turning && page < reader.pages.lastIndex)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                key(page, retry) {
                    ReaderAutoScrollControl(preferences, autoScroll, busy || turning || pageLoading || touching || error || message != null || settingsOpen || chaptersOpen,
                        paged = true, showButton = controlsVisible) {
                        if (currentBusy || turning || pageLoading || touching || error || settingsOpen || chaptersOpen) true else turn(1)
                    }
                }
                if (controlsVisible) {
                    MidnightQuietAction("Fit width", { view?.fit(true) })
                    MidnightQuietAction("Fit page", { view?.fit(false) })
                    MidnightQuietAction("Zoom out", { view?.zoom(1 / 1.5) })
                    MidnightQuietAction("Zoom in", { view?.zoom(1.5) })
                }
            }
        } else Spacer(Modifier.weight(1f))
        if (controlsVisible) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MidnightQuietAction("Previous chapter", { reader.previous?.let { onRead(it, reader.preview) } }, enabled = !busy && reader.previous?.unavailable == null && reader.previous != null)
            MidnightQuietAction("Next chapter", { reader.next?.let { onRead(it, reader.preview) } }, enabled = !busy && reader.next?.unavailable == null && reader.next != null)
            MidnightQuietAction("Choose chapter", { chaptersOpen = true }, enabled = !busy && chapters.isNotEmpty())
            MidnightQuietAction("Back to chapters", onClose)
            MidnightQuietAction("Reader settings", { settingsOpen = true }, enabled = !busy && settings != null)
        }
    }
    if (settingsOpen && settings != null) ReaderSettingsDialog(reader.unit, settings, onClose = { settingsOpen = false })
    if (chaptersOpen) ReaderChapterPicker(chapters, reader.unit, { chaptersOpen = false; onRead(it, reader.preview) }, { chaptersOpen = false })
}
