@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.anilili.ui.sources

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.anilili.data.AppGraph
import com.anilili.data.extensions.InstalledExtensionSource
import com.anilili.data.extensions.SourceForegroundStatus
import com.anilili.data.extensions.SourceMediaItem
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.PosterElement
import com.anilili.data.settings.SettingsStore
import com.anilili.ui.adaptive.CaptionedCardShape
import com.anilili.ui.adaptive.LocalAppDeviceProfile
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.components.*
import com.anilili.ui.dialogs.MidnightInlineNotice
import com.anilili.ui.dialogs.MidnightQuietAction
import com.anilili.ui.home.TvRailScrollSpec
import com.anilili.ui.home.rememberTvRailState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Provider rows share Home's poster sizes, presentation settings and TV resource budget. */
@Composable
internal fun SourceHomeFeed(source: InstalledExtensionSource, profile: String, selection: ContentSelection,
    inventoryRevision: Long, enabled: Boolean, header: @Composable () -> Unit, onSelect: (SourceMediaItem) -> Unit) {
    val revision by SettingsStore.extensionConfigurationRevision.collectAsState()
    val hideAdult by SettingsStore.hideAdultContent.collectAsState()
    val preferDub by SettingsStore.preferDub.collectAsState()
    val scope = rememberCoroutineScope()
    val controller = remember(source, profile, selection, inventoryRevision, revision, hideAdult, preferDub) {
        val route = "source-home:${source.ownerKey}"
        SourceHomeFeedController(scope, profile, selection, hideAdult,
            { AppGraph.sourceCatalog.homeSections(source.ownerKey, route, expectedProfile = profile) },
            { section, page, continuation -> AppGraph.sourceCatalog.popular(source.ownerKey, route, page,
                if (preferDub) "dub" else "sub", section, expectedProfile = profile, continuation = continuation) })
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    var started by remember(lifecycle) { mutableStateOf(lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) started = true
            if (event == Lifecycle.Event.ON_STOP) started = false
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    val active = started && enabled
    DisposableEffect(controller, active) {
        val window = if (active) SourceForegroundStatus.enter() else null
        controller.setActive(active)
        onDispose { controller.setActive(false); window?.close() }
    }
    val state by controller.state.collectAsState()
    val savedViews = rememberSaveableStateHolder()
    var expanded by rememberSaveable(profile, selection, source.ownerKey) { mutableStateOf<String?>(null) }
    val expandedRow = state.rows.firstOrNull { it.key == expanded }
    BackHandler(expanded != null) { expanded = null }
    if (expandedRow != null) {
        savedViews.SaveableStateProvider("grid:${expandedRow.key}") {
            SourceHomeGrid(expandedRow, active, controller, header, { expanded = null }, onSelect)
        }
        return
    }
    val device = LocalAppDeviceProfile.current
    savedViews.SaveableStateProvider("home") {
    val scroll = rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize(), state = scroll,
        contentPadding = PaddingValues(bottom = LocalAppChromeBottomInset.current + 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item("heading") {
            Column(Modifier.padding(horizontal = device.pagePadding, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                header()
                MidnightQuietAction("Refresh catalogue", controller::refresh, enabled = !state.discovering)
            }
        }
        if (state.discovering) item("discovering") { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = device.pagePadding)) }
        state.failure?.let { failure -> item("failure") {
            Column(Modifier.padding(horizontal = device.pagePadding)) {
                MidnightInlineNotice(failure)
                MidnightQuietAction("Retry catalogue", controller::refresh)
            }
        } }
        val first = state.rows.firstOrNull()
        if (first != null) item("hero") {
            DisposableEffect(controller, active, first.key) {
                val demand = if (active) controller.retainRow(first.key) else null
                onDispose { demand?.close() }
            }
            if (first.content.items.isNotEmpty()) SourceHomeHero(first.content.items.take(5), active, onSelect)
        }
        items(state.rows, key = { "row:${it.key}" }) { row ->
            DisposableEffect(controller, active, row.key) {
                val demand = if (active) controller.retainRow(row.key) else null
                onDispose { demand?.close() }
            }
            SourceHomeRail(row, active, { controller.request(row.key, append = true) },
                { controller.request(row.key, append = true, retry = true) }, { expanded = row.key }, onSelect)
        }
    }
    }
}

@Composable
private fun SourceHomeHero(items: List<SourceMediaItem>, active: Boolean, onSelect: (SourceMediaItem) -> Unit) {
    val device = LocalAppDeviceProfile.current
    val pager = rememberPagerState(pageCount = { items.size })
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalPager(pager, modifier = Modifier.fillMaxWidth().height(if (device.isTv) 330.dp else 380.dp)) { index ->
            val item = items[index]
            Box(Modifier.fillMaxSize().padding(horizontal = device.pagePadding)
                .onPreviewKeyEvent { event ->
                    if (!device.isTv || event.type != KeyEventType.KeyDown) false
                    else {
                        val next = when (event.key) {
                            Key.DirectionLeft -> pager.currentPage - 1
                            Key.DirectionRight -> pager.currentPage + 1
                            else -> -1
                        }
                        if (next !in items.indices) false
                        else {
                            if (event.nativeKeyEvent.repeatCount == 0 && !pager.isScrollInProgress)
                                scope.launch { pager.scrollToPage(next) }
                            true
                        }
                    }
                }.clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceVariant)) {
                if (active) (item.banner ?: item.cover)?.let { image ->
                    SourceArtwork(image, Modifier.fillMaxSize(), decodeWidth = if (device.useConservativeMemoryBudget) 576 else 960,
                        decodeHeight = if (device.useConservativeMemoryBudget) 324 else 540)
                }
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .9f)))))
                Column(Modifier.align(Alignment.BottomStart).padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(item.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                        color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text((item.genres.take(3) + listOfNotNull(item.ref.format)).joinToString(" · "),
                        color = Color.White.copy(alpha = .8f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Button({ onSelect(item) }, modifier = Modifier.focusHighlight()) { Text("View details") }
                }
            }
        }
        if (items.size > 1) Text("${pager.currentPage + 1} / ${items.size}", style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.align(Alignment.CenterHorizontally))
    }
}

@Composable
private fun SourceHomeRail(row: SourceHomeFeedRow, active: Boolean, load: () -> Unit, retry: () -> Unit,
    expand: () -> Unit, onSelect: (SourceMediaItem) -> Unit) {
    val device = LocalAppDeviceProfile.current
    val scroll = if (device.isTv) rememberTvRailState() else rememberLazyListState()
    val latestRow by rememberUpdatedState(row)
    val latestLoad by rememberUpdatedState(load)
    LaunchedEffect(scroll, active) {
        if (active) snapshotFlow { (scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) to latestRow.content.items.size }
            .distinctUntilChanged().collect { (last, count) ->
                if (count > 0 && last >= count - 4 && latestRow.content.more && latestRow.failure == null) latestLoad()
            }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = device.pagePadding), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(row.label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            MidnightQuietAction("See all", expand)
        }
        val cards: @Composable () -> Unit = {
            LazyRow(state = scroll, modifier = Modifier.focusRestorer().focusGroup(),
                contentPadding = PaddingValues(horizontal = device.pagePadding, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(if (device.isTv) 18.dp else 10.dp)) {
                items(row.content.items, key = ::sourceHomeItemKey) { item ->
                    SourceHomePoster(item, active, { onSelect(item) }, Modifier.width(device.posterWidth))
                }
            }
        }
        if (device.isTv) TvRailScrollSpec(cards) else cards()
        Box(Modifier.padding(horizontal = device.pagePadding)) { SourceHomeRowStatus(row, load, retry) }
    }
}

@Composable
private fun SourceHomeGrid(row: SourceHomeFeedRow, active: Boolean, controller: SourceHomeFeedController,
    header: @Composable () -> Unit, back: () -> Unit, onSelect: (SourceMediaItem) -> Unit) {
    val device = LocalAppDeviceProfile.current
    val scroll = rememberLazyGridState()
    val latest by rememberUpdatedState(row)
    DisposableEffect(controller, active, row.key) {
        val demand = if (active) controller.retainRow(row.key) else null
        onDispose { demand?.close() }
    }
    LaunchedEffect(controller, scroll, active) {
        if (active) snapshotFlow { (scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) to latest.content.items.size }
            .distinctUntilChanged().collect { (last, count) ->
                if (count > 0 && last >= count - 6 && latest.content.more && latest.failure == null)
                    controller.request(row.key, append = true)
            }
    }
    LazyVerticalGrid(columns = GridCells.Adaptive(device.gridMinWidth), state = scroll, modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = device.pagePadding, end = device.pagePadding, top = 20.dp,
            bottom = LocalAppChromeBottomInset.current + 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item("heading", span = { GridItemSpan(maxLineSpan) }) { header() }
        item("back", span = { GridItemSpan(maxLineSpan) }) {
            Column { MidnightQuietAction("Back to Home", back); Text(row.label, style = MaterialTheme.typography.titleLarge) }
        }
        items(row.content.items, key = ::sourceHomeItemKey) { item -> SourceHomePoster(item, active, { onSelect(item) }) }
        item("status", span = { GridItemSpan(maxLineSpan) }) {
            SourceHomeRowStatus(row, { controller.request(row.key, append = true) },
                { controller.request(row.key, append = true, retry = true) })
        }
    }
}

@Composable
private fun SourceHomeRowStatus(row: SourceHomeFeedRow, load: () -> Unit, retry: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (row.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        row.failure?.let { MidnightInlineNotice(it); MidnightQuietAction("Retry", retry) }
        row.content.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (row.content.page > 0 && row.content.items.isEmpty() && !row.loading && row.failure == null)
            Text("No visible titles on these pages.")
        // Keep a manual path for filtered-empty pages and accessibility. Loading never adds a focus target.
        if (row.content.more && row.failure == null) MidnightQuietAction("Load more", load)
    }
}

@Composable
private fun SourceHomePoster(item: SourceMediaItem, active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val device = LocalAppDeviceProfile.current
    val poster = rememberPosterElements()
    Column(modifier.focusHighlight(CaptionedCardShape)
        .semantics { contentDescription = item.title }
        .clickable(role = Role.Button, onClickLabel = "Open details", onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)) {
            if (active) item.cover?.let { SourceArtwork(it, Modifier.fillMaxSize()) }
            if (poster.shows(PosterElement.SCORE)) item.score?.takeIf { it > 0 }?.let {
                RatingBadge(it.toInt(), Modifier.align(Alignment.TopEnd).padding(5.dp))
            }
            if (poster.shows(PosterElement.ADULT) && item.isAdult == true)
                PosterTag("18+", Modifier.align(Alignment.TopStart).padding(5.dp))
            if (poster.shows(PosterElement.DUB) && (item.dubCount ?: 0) > 0)
                DubBadge(Modifier.align(Alignment.BottomStart).padding(5.dp))
        }
        if (poster.shows(PosterElement.TITLE)) Text(item.title,
            style = if (device.isTv) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.labelLarge,
            minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
        if (poster.shows(PosterElement.DETAILS)) Text(listOfNotNull(item.ref.format, item.status).joinToString(" · "),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
    }
}
