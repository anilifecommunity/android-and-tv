package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.model.MediaKind
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.*
import com.anilili.data.storage.AccountScope
import com.anilili.ui.adaptive.TvFocusTarget
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.adaptive.tvFocusTarget
import com.anilili.ui.components.LocalAppChromeBottomInset
import com.anilili.ui.components.PageSearch
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.*

private data class MovieSearchContext(
    val account: AccountScope,
    val inventory: Long,
    val configuration: Long,
    val nativeConfiguration: Long,
    val hideAdult: Boolean,
    val preferDub: Boolean,
    val incognito: Boolean,
) {
    suspend fun checkCurrent(source: SourceInventoryItem) {
        AppGraph.requireReadingAccount(account)
        check(SettingsStore.contentAvailability.value.moviesAndTv && SettingsStore.hideAdultContent.value == hideAdult &&
            SettingsStore.preferDub.value == preferDub && IncognitoMode.on == incognito &&
            AppGraph.sourceRegistry.changes.value == inventory &&
            AppGraph.nativeSourcePreferences.configurationChanges.value == nativeConfiguration &&
            SettingsStore.extensionConfigurationRevision.value == configuration &&
            SettingsStore.extensionSourceChoices.value?.disabled?.contains(source.key) == false)
    }

    suspend fun search(source: SourceInventoryItem, query: String, page: Int): SourceMediaPage {
        checkCurrent(source)
        val window = SourceForegroundStatus.enter()
        try {
            // Bind the profile before the controller admits a queued search, including every later page.
            val result = AppGraph.sourceSessions.callWithReceipt(source.key, "movie-search:${source.key}",
                SourceMethod.SEARCH, buildJsonArray {
                    add(query)
                    add(page)
                    add(buildJsonObject { put("category", if (preferDub) "dub" else "sub") })
                }, expectedProfile = account.profileId)
            check(result.installation == source.installation)
            val decoded = decodeSourceMediaPage(SourceCatalogOrigin(result.installation.baseUrl, result.source,
                result.profileId, result.configurationSha256, result.resources), result.value)
            checkCurrent(source)
            AppGraph.sourceSessions.requireCurrent(result)
            return decoded
        } finally {
            window.close()
        }
    }
}

@Composable
internal fun MovieSearchScreen(selection: ContentSelection, onSources: () -> Unit, onVideo: () -> Unit,
    onSchedule: () -> Unit, primaryFocus: TvFocusTarget? = null, vm: SourcesViewModel = viewModel()) {
    val inventory by vm.state.collectAsState()
    val active by Profiles.activeId.collectAsState()
    val profile = active ?: "default"
    val choices by SettingsStore.extensionSourceChoices.collectAsState()
    val registry by AppGraph.sourceRegistry.changes.collectAsState()
    val configuration by SettingsStore.extensionConfigurationRevision.collectAsState()
    val nativeConfiguration by AppGraph.nativeSourcePreferences.configurationChanges.collectAsState()
    val hideAdult by SettingsStore.hideAdultContent.collectAsState()
    val preferDub by SettingsStore.preferDub.collectAsState()
    val incognito by IncognitoMode.active.collectAsState()
    val availability by SettingsStore.contentAvailability.collectAsState()
    var account by remember(profile) { mutableStateOf<AccountScope?>(null) }
    var accountError by remember(profile) { mutableStateOf(false) }
    LaunchedEffect(profile) {
        AppGraph.mediaDatabase.changes.collectLatest {
            try {
                account = AppGraph.mediaDatabase.accountScope(profile)
                accountError = false
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { account = null; accountError = true }
        }
    }
    val current = account
    if (current == null || inventory.loading || inventory.profileId != profile || inventory.inventoryRevision != registry ||
        choices == null || !availability.moviesAndTv || selection.mode != ContentMode.MOVIE_TV) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(when {
                accountError -> "Could not open this profile. Return to Search to try again."
                choices == null -> "Source preferences are unavailable. Review your sources to search."
                else -> inventory.message ?: "Loading movie sources…"
            })
            MidnightQuietAction("Sources", onSources, Modifier.tvFocusTarget(primaryFocus))
            MidnightQuietAction("Release calendar", onSchedule)
        }
        return
    }
    val context = MovieSearchContext(current, registry, configuration, nativeConfiguration, hideAdult, preferDub, incognito)
    // No saved state, global history or automatic resubmission after account or authority changes.
    key(context, choices, selection) {
        var filter by remember { mutableStateOf(selection) }
        val available = remember(inventory.items, filter) { movieSearchSources(inventory, profile, choices, filter) }
        MovieSearchContent(context, available, filter, { filter = it }, primaryFocus, onSources, onVideo, onSchedule)
    }
}

@Composable
private fun MovieSearchContent(context: MovieSearchContext, available: List<SourceInventoryItem>,
    filter: ContentSelection, onFilter: (ContentSelection) -> Unit, primaryFocus: TvFocusTarget?,
    onSources: () -> Unit, onVideo: () -> Unit, onSchedule: () -> Unit) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf(setOfNotNull(available.firstOrNull { it.movieDescriptor() != null }?.key)) }
    val selected = available.filter { it.key in chosen }
    var picker by remember { mutableStateOf(false) }
    var library by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf<MovieSearchHit?>(null) }
    var browsing by remember { mutableStateOf<SourceInventoryItem?>(null) }
    var search by remember(filter, chosen) { mutableStateOf<MovieSearch?>(null) }
    val run = search
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    DisposableEffect(lifecycle, run) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) run?.stop() }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer); run?.stop() }
    }
    val results = run?.pages.orEmpty()
    val busy = results.any { it.loading }
    var order by remember(run) { mutableStateOf(MovieSearchOrder.SOURCE) }
    var genre by remember(run) { mutableStateOf<String?>(null) }
    val genres = remember(results) { movieSearchGenres(results) }
    val activeGenre = genre?.takeIf { it in genres }
    val hits = remember(results, order, activeGenre) { movieSearchHits(results, order, activeGenre) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 24.dp,
        bottom = LocalAppChromeBottomInset.current + 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("Search Movies & TV", style = MaterialTheme.typography.headlineLarge) }
        item {
            PageSearch(query, { query = it.take(512) }, "Movie or series title", "Clear title",
                modifier = Modifier.tvFocusTarget(primaryFocus))
        }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf(null to "All", MediaKind.MOVIE to "Movies", MediaKind.TV to "TV")) { (kind, label) ->
                    FilterChip(filter.streamingKind == kind, { onFilter(filter.copy(streamingKind = kind)) },
                        { Text(label) }, Modifier.focusHighlight())
                }
            }
        }
        item {
            MidnightSettingRow("Search providers", enabled = available.isNotEmpty(), onClick = { picker = true },
                description = when {
                    available.isEmpty() -> "No enabled providers for this filter. Manage your sources or change the filter."
                    selected.isEmpty() -> "Choose which providers receive your search."
                    else -> "Search sends your title to " + selected.joinToString { it.name } + "."
                })
        }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    if (busy) MidnightFilledAction("Stop search", { run?.stop() })
                    else MidnightFilledAction("Search", {
                        val title = query.trim()
                        if (title.isNotEmpty() && selected.isNotEmpty()) {
                            search = MovieSearch(scope, title, selected, filter, context.hideAdult) { source, number ->
                                context.search(source, title, number)
                            }.also { it.start() }
                        }
                    }, enabled = query.isNotBlank() && selected.isNotEmpty())
                }
                if (selected.size == 1) item {
                    MidnightQuietAction("Browse provider", { run?.stop(); browsing = selected.single() })
                }
                item { MidnightQuietAction("Release calendar", { run?.stop(); onSchedule() }) }
                item { MidnightQuietAction("Sources", { run?.stop(); onSources() }) }
                item { MidnightQuietAction("Source library", { run?.stop(); library = true }) }
            }
        }
        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (run != null) {
            item { Text("${hits.size} results for “${run.query}”", style = MaterialTheme.typography.titleMedium) }
            if (results.any { it.results.items.isNotEmpty() }) item {
                MovieSearchFilters(order, { order = it }, genres, activeGenre, { genre = it },
                    results.any { page -> page.results.items.any { it.score != null } })
            }
            items(results.filter { it.failed || it.results.message != null }, key = { it.source.key }) { page ->
                if (page.failed) MidnightQuietAction("Retry ${page.source.name}", { run.more(page) })
                page.results.message?.let { MidnightInlineNotice("${page.source.name} · $it") }
            }
            if (!busy && hits.isEmpty() && results.any { !it.failed }) item {
                Text(if (activeGenre == null) "No matching titles on these pages. Try another title or provider."
                    else "No matches in this genre. Choose All genres to see all results.")
            }
            items(hits, key = { "${it.source.key}:${it.item.ref.target}" }) { hit ->
                MovieSearchRow(hit, context.account) { run.stop(); opened = hit }
            }
            items(results.filter { it.results.more && !it.failed }, key = { "more:${it.source.key}" }) { page ->
                MidnightQuietAction("More from ${page.source.name}", { run.more(page) }, enabled = !page.loading)
            }
        }
    }
    if (picker) MovieSearchPicker(available, selected.map { it.key }.toSet(), { picker = false }) {
        chosen = it
        picker = false
    }
    if (library) SourceLibraryDialog({ library = false }, onVideo, contentSelection = filter)
    (opened?.source ?: browsing)?.installation?.let { installed ->
        SourceBrowseDialog(installed, { opened = null; browsing = null }, onVideoReady = onVideo,
            initialItem = opened?.item, initialAccount = context.account, selection = filter)
    }
}

@Composable
private fun MovieSearchFilters(order: MovieSearchOrder, onOrder: (MovieSearchOrder) -> Unit,
    genres: List<String>, genre: String?, onGenre: (String?) -> Unit, scores: Boolean) {
    Column {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(MovieSearchOrder.entries.filter { scores || it != MovieSearchOrder.SCORE }) { choice ->
                FilterChip(order == choice, { onOrder(choice) }, { Text(choice.label) }, Modifier.focusHighlight())
            }
        }
        if (genres.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { FilterChip(genre == null, { onGenre(null) }, { Text("All genres") }, Modifier.focusHighlight()) }
            items(genres) { label ->
                FilterChip(label == genre, { onGenre(label) }, { Text(label) }, Modifier.focusHighlight())
            }
        }
    }
}

@Composable
private fun MovieSearchPicker(available: List<SourceInventoryItem>, selected: Set<String>,
    dismiss: () -> Unit, applySelection: (Set<String>) -> Unit) {
    var draft by remember { mutableStateOf(selected) }
    MidnightModal(onDismiss = dismiss) {
        MidnightModalTitle("Search providers", "Choose up to $MOVIE_SEARCH_SOURCE_LIMIT. Each receives the title when you search.", null)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(available, key = { it.key }) { source ->
                val checked = source.key in draft
                MidnightSettingSwitchRow(source.name, checked, { enabled ->
                    draft = if (enabled) draft + source.key else draft - source.key
                }, enabled = checked || draft.size < MOVIE_SEARCH_SOURCE_LIMIT,
                    description = if (source.movieDescriptor() == null) "Content types unconfirmed" else null)
            }
        }
        MidnightFilledAction("Apply", { applySelection(draft) }, enabled = draft.isNotEmpty())
        MidnightQuietAction("Cancel", dismiss)
    }
}

@Composable
private fun MovieSearchRow(hit: MovieSearchHit, account: AccountScope, open: () -> Unit) {
    val item = hit.item
    val kind = if (item.ref.kind == MediaKind.MOVIE) "Movie" else "TV"
    val summary = listOfNotNull(kind, hit.source.name, item.quality, item.score?.let { "Score $it" },
        item.genres.take(3).joinToString().ifBlank { null }).joinToString(" · ")
    MidnightSettingRow(item.title, description = summary, onClick = open, leading = item.cover?.let { cover ->
        { SourceArtwork(cover, Modifier.size(54.dp, 81.dp).clip(MaterialTheme.shapes.small), account) }
    })
}
