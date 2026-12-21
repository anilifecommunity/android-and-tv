package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anilili.data.extensions.InstalledExtensionSource
import com.anilili.data.extensions.SourceMediaItem
import com.anilili.data.extensions.SourceForegroundStatus
import com.anilili.data.model.MediaKind
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.components.PageSearch
import com.anilili.ui.dialogs.*

@Composable
internal fun SourceBrowseDialog(source: InstalledExtensionSource, onDismiss: () -> Unit,
    onVideoReady: (() -> Unit)? = null, playbackOnly: Boolean = false, inPictureInPicture: Boolean = false,
    onPictureInPictureReadyChanged: (Boolean) -> Unit = {}, initialItem: SourceMediaItem? = null,
    initialAccount: com.anilili.data.storage.AccountScope? = null, initialUnitId: String? = null,
    selection: com.anilili.data.settings.ContentSelection? = null,
    reconnectSaved: com.anilili.data.library.SavedSourceItem? = null) {
    val factory = remember(source.ownerKey, initialItem, initialAccount, initialUnitId, selection) { object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = SourceBrowseViewModel(source.ownerKey, initialItem = initialItem,
            initialAccount = initialAccount, initialUnitId = initialUnitId, selection = selection,
            startReconnecting = reconnectSaved != null && reconnectSaved.bindingReceipt == null) as T
    } }
    val store = remember(source.ownerKey, initialItem, initialAccount, initialUnitId, selection) { ViewModelStore() }
    val storeOwner = remember(store) { object : ViewModelStoreOwner { override val viewModelStore = store } }
    val vm: SourceBrowseViewModel = viewModel(viewModelStoreOwner = storeOwner, factory = factory)
    DisposableEffect(store) { onDispose { vm.stop(keepVideo = true); store.clear() } }
    val state by vm.state.collectAsState()
    val language by com.anilili.data.settings.SettingsStore.menuLanguage.collectAsState()
    val hideAdult by com.anilili.data.settings.SettingsStore.hideAdultContent.collectAsState()
    val retained by com.anilili.data.AppGraph.sourceVideoPlayback.state.collectAsState()
    var downloadPicker by remember(state.detail?.item) { mutableStateOf(false) }
    var homePicker by remember { mutableStateOf(false) }
    var filtersOpen by remember { mutableStateOf(false) }
    val browserRequest = state.browserRequest
    var browserOpen by remember(browserRequest) { mutableStateOf(false) }
    LaunchedEffect(browserRequest) { if (browserRequest != null) filtersOpen = false }
    if (browserRequest != null) {
        if (browserOpen) CompiledSourceBrowserDialog(browserRequest,
            onDismiss = { browserOpen = false; vm.browserClosed(browserRequest, false) },
            onDone = { browserOpen = false; vm.browserClosed(browserRequest, true) },
            beforeOpen = { vm.prepareBrowserRequest(browserRequest) })
        else MidnightConfirmDialog(onDismiss = { vm.dismissBrowserRequest(browserRequest) }, kicker = "Source verification",
            title = browserRequest.name, body = "This source needs you to sign in or finish verification. Open its private website, then choose Done to retry your request.",
            confirmText = "Open source website", onConfirm = { browserOpen = vm.beginBrowserRequest(browserRequest) })
    }
    if (filtersOpen && browserRequest == null) SourceFiltersDialog(state.filterOptions, state.filters, state.query.trim(), state.filtersLoading, state.message,
        onDismiss = { filtersOpen = false; vm.dismissFilters() }, onApply = vm::applyFilters,
        onReload = vm::loadFilters, onClear = vm::clearFilters)
    val resultsScroll = rememberLazyListState()
    val detailsScroll = key(state.detail?.item?.ref?.target) { rememberLazyListState() }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    DisposableEffect(vm, lifecycle) {
        var window: AutoCloseable? = null
        fun start() { if (window == null) { window = SourceForegroundStatus.enter(); vm.show() } }
        fun stop() { vm.stop(keepVideo = true); window?.close(); window = null }
        val observer = LifecycleEventObserver { _, event -> when (event) {
            Lifecycle.Event.ON_START -> start()
            Lifecycle.Event.ON_STOP -> stop()
            else -> Unit
        } }
        lifecycle?.addObserver(observer)
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) start()
        onDispose { lifecycle?.removeObserver(observer); stop() }
    }
    state.video?.let { video ->
        if (onVideoReady != null) { LaunchedEffect(video) { onVideoReady() }; return }
        SourceVideoScreen(video, state.busy, state.message, state.saveFailed,
            { url, position, duration, final -> vm.videoPosition(video, url, position, duration, final) },
            { vm.playVideo(video.unit, it) }, vm::back, { vm.leaveUnsavedVideo(video) },
            { unit, auto -> vm.playVideo(unit, autoAdvanced = auto) }, state.units.orEmpty(),
            inPictureInPicture, onPictureInPictureReadyChanged)
        return
    }
    if (playbackOnly) {
        BackHandler { if (!state.busy) vm.back() }
        Box(Modifier.fillMaxSize()) {
            if (!inPictureInPicture) Column(Modifier.align(androidx.compose.ui.Alignment.Center).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.busy || state.message == null) CircularProgressIndicator()
                state.message?.let { Text(it) }
                if (!state.busy && state.message != null) {
                    MidnightQuietAction("Retry", vm::retryVideo)
                    MidnightQuietAction("Back to Sources", vm::back)
                    val pending = retained?.video
                    if (state.saveFailed && pending != null) MidnightQuietAction("Leave without saving this position", { vm.leaveUnsavedVideo(pending) })
                }
            }
        }
        return
    }
    state.reader?.let { reader ->
        SourceNovelReader(reader, reader.chapters, state.busy, state.message, vm::readerPosition, vm::readNovel, vm::back, { vm.retryReadingSave(reader.unit) },
            if (state.saveFailed) ({ vm.leaveUnsavedReader(reader.unit) }) else null)
        return
    }
    state.imageReader?.let { reader ->
        SourceImageReader(reader, reader.chapters, state.busy, state.message, vm::imagePosition, vm::flushImagePosition, vm::readImages, vm::back, { vm.retryReadingSave(reader.unit) },
            if (state.saveFailed) ({ vm.leaveUnsavedReader(reader.unit) }) else null, vm::verifyImage)
        return
    }
    if (downloadPicker) ReadingDownloadDialog(source.ownerKey, state.units.orEmpty(), vm::downloadChapters, { downloadPicker = false })
    if (homePicker && !state.detailsOpen) MidnightModal(onDismiss = { homePicker = false }) {
        MidnightModalTitle(source.name, "Catalogue", null)
        val scroll = rememberLazyListState(initialFirstVisibleItemIndex = state.homeSections.indexOfFirst { it.id == state.homeSection?.id }.coerceAtLeast(0))
        val labels = remember(state.homeSections) { state.homeSections.groupingBy { it.label }.eachCount() }
        LazyColumn(Modifier.weight(1f, fill = false), state = scroll) {
            itemsIndexed(state.homeSections, key = { _, section -> section.id }) { index, section ->
                MidnightChoiceRow(section.label, selected = section.id == state.homeSection?.id,
                    trailing = (index + 1).toString().takeIf { labels.getValue(section.label) > 1 },
                    onSelect = { homePicker = false; vm.homeSection(section.id) }, enabled = !state.busy)
            }
        }
        MidnightFilledAction("Done", { homePicker = false })
    }
    val back = { if (state.detailsOpen) vm.back() else onDismiss() }
    MidnightPage(onDismiss = back) {
        if (state.imageRetry != null && state.browserRequest == null)
            MidnightQuietAction("Resume original reading page", vm::retryImageChapter, enabled = !state.busy)
        Text(if (state.detailsOpen) state.detail?.item?.title ?: "Details" else source.name,
            style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp),
            state = if (state.detailsOpen) detailsScroll else resultsScroll,
            contentPadding = PaddingValues(vertical = 16.dp)) {
            if (!state.detailsOpen) {
                item {
                    if (state.reconnecting) Text("Reconnect ${reconnectSaved?.item?.title ?: initialItem?.title.orEmpty()}. Choose the original title from this source.")
                    selection?.let {
                        Text("Content: ${it.mode.label(language)}${it.streamingKind?.let { kind -> " · ${kind.name}" }.orEmpty()}${it.comicFormat?.let { format -> " · ${format.label()}" }.orEmpty()}")
                        if (it.comicFormat != null && it.mode == com.anilili.data.settings.ContentMode.COMICS)
                            Text("This view uses declared classifications. Unclassified reading titles remain available in Comics with All selected.")
                    }
                    PageSearch(state.query, vm::query, "Search this source", "Clear catalogue search", resultSummary = "${state.items.size} results")
                    if (state.filters != null) Text("Filtered search catalogue", style = MaterialTheme.typography.bodySmall)
                    else if (state.homeSections.size > 1) MidnightQuietAction("Catalogue: ${state.homeSection?.label ?: "Choose"}",
                        { homePicker = true }, enabled = !state.busy)
                    MidnightQuietAction(if (state.query.isBlank()) "Refresh catalogue" else "Search", vm::refresh, enabled = !state.busy)
                    if (source.identity.startsWith("kotatsu:") && state.query.trim().startsWith("https://", ignoreCase = true))
                        MidnightQuietAction("Open pasted link", vm::openPastedLink, enabled = !state.busy)
                    if (source.identity.startsWith("kotatsu:") || source.identity.startsWith("mihon:")) MidnightQuietAction(if (state.filters == null) "Filters" else "Filters (applied)",
                        { filtersOpen = true; vm.loadFilters() }, enabled = !state.busy && !state.filtersLoading)
                }
                items(state.items, key = { "${it.ref.kind.name}:${it.ref.mediaKey}" }) { item ->
                    val cover = item.cover
                    MidnightSettingRow(item.title, description = listOfNotNull(item.ref.format, item.status).joinToString(" · ").ifEmpty { null },
                        onClick = { vm.select(item) }, enabled = !state.busy,
                        leading = if (cover == null) null else { { SourceArtwork(cover, Modifier.size(54.dp, 81.dp).clip(MaterialTheme.shapes.small)) } })
                }
                if (!state.busy && state.page > 0 && state.items.isEmpty()) item { Text("No visible results on these pages.") }
                if (state.more) item { MidnightQuietAction("Load more", vm::more, enabled = !state.busy) }
            } else {
                state.detail?.let { detail ->
                    item {
                        if (state.reconnecting && reconnectSaved != null) SourceReconnectControl(source, detail.item,
                            reconnectSaved, !state.busy, initialAccount)
                        else SourceLibraryControl(source, detail.item, enabled = !state.busy, expectedAccount = initialAccount)
                    }
                    detail.item.cover?.let { cover -> item { SourceArtwork(cover, Modifier.size(128.dp, 192.dp).clip(MaterialTheme.shapes.small)) } }
                    detail.description?.let { item { Text(it, Modifier.focusHighlight().focusable()) } }
                    detail.contentClassification?.let { rating -> item {
                        Text("Content rating: ${rating.label}${rating.region?.let { " ($it)" }.orEmpty()} · ${rating.source}",
                            Modifier.focusHighlight().focusable(), style = MaterialTheme.typography.bodyMedium)
                        rating.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    } }
                    val credits = listOfNotNull(detail.author, detail.artist).distinct().joinToString(" · ")
                    if (credits.isNotEmpty()) item { Text(credits, style = MaterialTheme.typography.bodyMedium) }
                    items(sourceTitleAudioChoices(detail.item), key = { "audio:${it.category}" }) { choice ->
                        MidnightSettingRow("${choice.label} · ${choice.count} episodes",
                            description = if (choice.category == state.audioCategory) "Selected for this title" else null,
                            enabled = !state.busy && choice.count > 0, onClick = { vm.audioCategory(choice.category) })
                    }
                    if (detail.cast.isNotEmpty()) item { Text("Cast", style = MaterialTheme.typography.titleMedium) }
                    itemsIndexed(detail.cast, key = { index, _ -> "cast:$index" }) { _, member ->
                        Column(Modifier.fillMaxWidth().focusHighlight().focusable().padding(8.dp)) {
                            member.image?.let { SourceArtwork(it, Modifier.size(54.dp, 81.dp).clip(MaterialTheme.shapes.small)) }
                            Text(member.name, style = MaterialTheme.typography.titleMedium)
                            member.role?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            member.voiceActor?.let { Text("Voiced by $it", style = MaterialTheme.typography.bodyMedium) }
                            member.voiceImage?.let { SourceArtwork(it, Modifier.size(54.dp, 81.dp).clip(MaterialTheme.shapes.small)) }
                        }
                    }
                    val related = detail.recommendations.filter { (!hideAdult || it.isAdult == false) && (selection == null || selection.matches(it.ref)) }
                    if (related.isNotEmpty()) item { Text("Related titles", style = MaterialTheme.typography.titleMedium) }
                    items(related, key = { "related:${it.ref.target}" }) { relatedItem ->
                        MidnightSettingRow(relatedItem.title, description = relatedItem.ref.format, enabled = !state.busy,
                            onClick = { vm.select(relatedItem) }, leading = relatedItem.cover?.let { cover ->
                                { SourceArtwork(cover, Modifier.size(54.dp, 81.dp).clip(MaterialTheme.shapes.small)) }
                            })
                    }
                    if (detail.omittedRecommendations > 0) item {
                        Text("${detail.omittedRecommendations} additional recommendations are unavailable in this source's current list.",
                            Modifier.focusHighlight().focusable(), style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.units == null && !state.reconnecting) item { MidnightQuietAction("Load chapters or episodes", vm::chapters, enabled = !state.busy) }
                }
                state.units?.takeUnless { state.reconnecting }?.let { units ->
                    if (units.any { it.media.kind in setOf(MediaKind.MANGA, MediaKind.COMIC, MediaKind.NOVEL) && it.unavailable == null }) item {
                        MidnightQuietAction("Download chapters", { downloadPicker = true }, enabled = !state.busy)
                    }
                    if (units.isEmpty()) item { Text("This source returned no chapters or episodes.") }
                    items(units, key = { it.unitId }) { unit ->
                        Column(Modifier.fillMaxWidth().focusHighlight().focusable().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(unit.title, style = MaterialTheme.typography.titleMedium)
                            val subtitle = listOfNotNull(unit.season?.let { "Season $it" }, unit.ordinal, unit.scanlatorLabel, unit.unavailable).joinToString(" · ")
                            if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodyMedium)
                            if (unit.media.kind in setOf(MediaKind.MANGA, MediaKind.COMIC, MediaKind.NOVEL)) {
                                SourceReadingMark(unit, enabled = !state.busy, expectedAccount = initialAccount)
                            }
                            if (unit.media.kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) && unit.unavailable == null) {
                                MidnightQuietAction("Play / resume", { vm.playVideo(unit) }, enabled = !state.busy)
                            }
                            if (unit.media.kind == MediaKind.NOVEL && unit.unavailable == null) {
                                MidnightQuietAction("Read", { vm.readNovel(unit) }, enabled = !state.busy)
                                MidnightQuietAction("Preview", { vm.readNovel(unit, preview = true) }, enabled = !state.busy)
                                MidnightQuietAction("Download", { vm.downloadChapters(listOf(unit)) }, enabled = !state.busy)
                            }
                            if (unit.media.kind in setOf(MediaKind.MANGA, MediaKind.COMIC) && unit.unavailable == null) {
                                MidnightQuietAction("Read", { vm.readImages(unit) }, enabled = !state.busy)
                                MidnightQuietAction("Preview", { vm.readImages(unit, preview = true) }, enabled = !state.busy)
                                MidnightQuietAction("Download", { vm.downloadChapters(listOf(unit)) }, enabled = !state.busy)
                            }
                        }
                    }
                }
            }
            if (state.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            state.message?.let { message -> item { MidnightInlineNotice(message) } }
            if (state.detailsOpen && state.detail == null && !state.busy && state.message != null &&
                !state.reconnecting && reconnectSaved != null) item {
                MidnightQuietAction("Find this title in the current source", vm::reconnectSavedTitle)
            }
        }
        MidnightFilledAction(if (state.detailsOpen) "Back to results" else "Close", back)
    }
}
