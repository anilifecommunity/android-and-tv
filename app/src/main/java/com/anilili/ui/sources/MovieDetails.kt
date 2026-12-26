package com.anilili.ui.sources

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.model.MediaKind
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.storage.*
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.components.PageSearch
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class MovieSection { PLAY, ABOUT, CAST, RELATED }

@Composable
internal fun MovieDetails(detail: SourceMediaDetail, source: InstalledExtensionSource, state: SourceBrowseState,
    expectedAccount: AccountScope?, scroll: LazyListState, modifier: Modifier, onLoad: () -> Unit,
    onPlay: (SourceMediaUnit, Boolean) -> Unit, related: List<SourceMediaItem>, onRelated: (SourceMediaItem) -> Unit) {
    val title = detail.item
    val film = title.ref.kind == MediaKind.MOVIE
    val units = remember(state.units, title) {
        state.units.orEmpty().filter { it.profileId == title.profileId && it.media.target == title.ref.target &&
            it.configurationSha256 == title.configurationSha256 }
    }
    val privateMode by IncognitoMode.active.collectAsState()
    val changes by AppGraph.mediaDatabase.changes.collectAsState()
    var origin by remember(title, expectedAccount) { mutableStateOf<PhysicalProgressOrigin?>(null) }
    var history by remember(units, expectedAccount) { mutableStateOf<Map<String, VideoPosition>>(emptyMap()) }
    var failure by remember(title) { mutableStateOf<String?>(null) }
    var saving by remember(title) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(title, units, expectedAccount, changes, retry) {
        try {
            val account = expectedAccount ?: AppGraph.mediaDatabase.accountScope(title.profileId)
            check(account.profileId == title.profileId)
            AppGraph.requireReadingAccount(account)
            val captured = AppGraph.videoProgress.captureProgressOrigin(account)
            val saved = AppGraph.videoProgress.moviePositions(account, title.ref, units.mapTo(hashSetOf()) { it.unitId })
            AppGraph.requireReadingAccount(account)
            origin = captured
            history = saved
            failure = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            origin = null
            history = emptyMap()
            failure = "Could not load watch progress."
        }
    }
    val enabled = !state.busy && !saving
    val mark: (SourceMediaUnit, Boolean) -> Unit = mark@{ unit, watched ->
        val captured = origin ?: return@mark
        if (saving || state.busy || privateMode || unit !in units) return@mark
        saving = true
        scope.launch {
            try {
                AppGraph.requireReadingAccount(captured.account)
                AppGraph.videoProgress.markMovieWatched(captured.account, title.ref, unit.unitId, watched, captured)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failure = "Could not update watch progress." }
            finally { saving = false }
        }
    }
    val primary = remember(units, history) { moviePrimaryUnit(units, history) }
    val seasons = remember(units) { units.mapNotNull { it.season }.distinct().sorted() }
    var season by remember(units) { mutableStateOf<Long?>(null) }
    var filter by remember { mutableStateOf(MovieWatchFilter.ALL) }
    var query by remember { mutableStateOf("") }
    var reverse by remember { mutableStateOf(false) }
    var section by remember(detail) { mutableStateOf(MovieSection.PLAY) }
    val shown = remember(units, history, season, filter, query, reverse) {
        filterMovieUnits(units, history, filter, season, query, reverse)
    }
    val playLabel = if (!film) "Episodes" else if (units.size > 1) "Editions" else "Movie"
    val tabs = buildList {
        add(MovieSection.PLAY to playLabel)
        add(MovieSection.ABOUT to "Overview")
        if (detail.cast.isNotEmpty()) add(MovieSection.CAST to "Cast")
        if (related.isNotEmpty() || detail.omittedRecommendations > 0) add(MovieSection.RELATED to "Related")
    }
    LazyColumn(modifier, state = scroll, contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { MovieSummary(detail, expectedAccount, expanded = section == MovieSection.ABOUT) }
        if (state.busy || saving) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        state.message?.let { item { MidnightInlineNotice(it) } }
        failure?.let { error -> item {
            MidnightInlineNotice(error)
            MidnightQuietAction("Reload progress", { retry++ }, enabled = enabled)
        } }
        if (state.units == null) item {
            MidnightFilledAction(if (film) "Load movie options" else "Load episodes", onLoad, enabled = enabled)
        } else if (primary != null) item {
            val saved = history[primary.unitId]
            val action = movieActionLabel(film, saved)
            if (units.size > 1) Text(movieUnitLabel(primary), style = MaterialTheme.typography.titleSmall)
            MidnightFilledAction(action, { onPlay(primary, false) }, enabled = enabled)
            if (saved != null && !saved.completed && saved.positionMs > 0)
                MidnightQuietAction("Start from beginning", { onPlay(primary, true) }, enabled = enabled)
        }
        item { SourceLibraryControl(source, title, enabled = enabled, expectedAccount = expectedAccount) }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(tabs) { (id, label) ->
                    FilterChip(section == id, { section = id }, { Text(label) }, modifier = Modifier.focusHighlight())
                }
            }
        }
        when (section) {
            MovieSection.PLAY -> if (state.units != null) {
                if (units.isEmpty()) item { Text(if (film) "No editions available from this source." else "No episodes available from this source.") }
                if (units.size > 1) {
                    item {
                        Text("${history.values.count { it.completed }} of ${units.size} watched", style = MaterialTheme.typography.titleSmall)
                        if (!film && seasons.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            item { FilterChip(season == null, { season = null }, { Text("All seasons") }, modifier = Modifier.focusHighlight()) }
                            items(seasons) { number ->
                                FilterChip(season == number, { season = number },
                                    { Text(if (number == 0L) "Specials" else "Season $number") }, modifier = Modifier.focusHighlight())
                            }
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(MovieWatchFilter.entries) { choice ->
                                FilterChip(filter == choice, { filter = choice }, { Text(choice.label) }, modifier = Modifier.focusHighlight())
                            }
                            item { FilterChip(reverse, { reverse = !reverse }, { Text("Reverse order") }, modifier = Modifier.focusHighlight()) }
                        }
                        PageSearch(query, { query = it }, if (film) "Find an edition" else "Find an episode",
                            "Clear filter", resultSummary = "${shown.size} results")
                    }
                    if (shown.isEmpty()) item {
                        Text("Nothing matches these filters.")
                        MidnightQuietAction("Clear filters", { query = ""; season = null; filter = MovieWatchFilter.ALL })
                    }
                }
                items(if (units.size > 1) shown else units, key = { "video:${it.unitId}" }) { unit ->
                    MovieUnitRow(unit, history[unit.unitId], expectedAccount, enabled,
                        canMark = !privateMode && origin != null, primaryOnly = units.size == 1, onPlay, mark)
                }
            }
            MovieSection.ABOUT -> {
                detail.contentClassification?.let { rating -> item {
                    Text(listOfNotNull(rating.label, rating.region, rating.source, rating.description).joinToString(" · "),
                        Modifier.focusHighlight().focusable())
                } }
                listOfNotNull(detail.author, detail.artist).distinct().forEach { credit ->
                    item { Text(credit, Modifier.focusHighlight().focusable()) }
                }
                item { Text("Source · ${source.name}", Modifier.focusHighlight().focusable()) }
            }
            MovieSection.CAST -> items(detail.cast) { person ->
                Row(Modifier.fillMaxWidth().focusHighlight().focusable(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    person.image?.let { SourceArtwork(it, Modifier.size(56.dp, 80.dp), expectedAccount) }
                    Column(Modifier.weight(1f)) {
                        Text(person.name, style = MaterialTheme.typography.titleMedium)
                        person.role?.let { Text(it) }
                        person.voiceActor?.let { Text("Voiced by $it") }
                    }
                    person.voiceImage?.let { SourceArtwork(it, Modifier.size(56.dp, 80.dp), expectedAccount) }
                }
            }
            MovieSection.RELATED -> {
                items(related) { result ->
                    MidnightSettingRow(result.title, description = result.ref.format, enabled = enabled,
                        onClick = { onRelated(result) }, leading = result.cover?.let { cover ->
                            { SourceArtwork(cover, Modifier.size(56.dp, 84.dp), expectedAccount) }
                        })
                }
                if (detail.omittedRecommendations > 0) item { Text("${detail.omittedRecommendations} additional titles unavailable.") }
            }
        }
    }
}

@Composable
private fun MovieSummary(detail: SourceMediaDetail, account: AccountScope?, expanded: Boolean) {
    val title = detail.item
    val meta = listOfNotNull(if (title.ref.kind == MediaKind.TV) "TV series" else "Movie", title.status,
        title.quality, title.dubBadge, title.score?.let { "Score $it" }, detail.contentClassification?.label).distinct()
    Row(Modifier.fillMaxWidth().focusHighlight().focusable(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        title.cover?.let { SourceArtwork(it, Modifier.size(88.dp, 132.dp).clip(MaterialTheme.shapes.small), account) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(meta.joinToString(" · "), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            title.englishTitle?.takeIf { it != title.title }?.let { Text(it) }
            if (title.genres.isNotEmpty()) Text(title.genres.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            detail.description?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun MovieUnitRow(unit: SourceMediaUnit, saved: VideoPosition?, account: AccountScope?, enabled: Boolean,
    canMark: Boolean, primaryOnly: Boolean, onPlay: (SourceMediaUnit, Boolean) -> Unit, mark: (SourceMediaUnit, Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().focusHighlight().focusable(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            unit.thumbnail?.let { SourceArtwork(it, Modifier.size(96.dp, 60.dp).clip(MaterialTheme.shapes.small), account) }
            Column(Modifier.weight(1f)) {
                Text(movieUnitLabel(unit), style = MaterialTheme.typography.titleMedium)
                val info = listOfNotNull(unit.date, unit.scanlatorLabel, unit.unavailable,
                    saved?.let { if (it.completed) "Watched" else if (it.positionMs > 0) movieTimeLabel(it.positionMs) else null },
                    saved?.durationMs?.takeIf { it > 0 }?.let { "${movieTimeLabel(it)} total" })
                if (info.isNotEmpty()) Text(info.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                unit.description?.let { Text(it, maxLines = 3, overflow = TextOverflow.Ellipsis) }
            }
        }
        if (saved != null && saved.durationMs > 0) LinearProgressIndicator(
            progress = { if (saved.completed) 1f else (saved.positionMs.toFloat() / saved.durationMs).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
        if (!primaryOnly && unit.unavailable == null) {
            MidnightQuietAction(movieActionLabel(unit.media.kind == MediaKind.MOVIE, saved), { onPlay(unit, false) }, enabled = enabled)
            if (saved != null && !saved.completed && saved.positionMs > 0)
                MidnightQuietAction("Start from beginning", { onPlay(unit, true) }, enabled = enabled)
        }
        if (canMark) MidnightQuietAction(if (saved?.completed == true) "Mark unwatched" else "Mark watched",
            { mark(unit, saved?.completed != true) }, enabled = enabled)
    }
}
