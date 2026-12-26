package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.library.*
import com.anilili.data.model.MediaKind
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.components.LocalAppChromeBottomInset
import com.anilili.ui.dialogs.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.*

/** CloudStream supplies epoch timestamps. Date-only strings must keep their calendar day. */
internal fun movieReleaseDay(value: String?, zone: ZoneId): LocalDate? {
    val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return try {
        when {
            text.length == 10 && text[4] == '-' -> LocalDate.parse(text)
            text.length == 10 && text.all(Char::isDigit) -> Instant.ofEpochSecond(text.toLong()).atZone(zone).toLocalDate()
            text.length == 13 && text.all(Char::isDigit) -> Instant.ofEpochMilli(text.toLong()).atZone(zone).toLocalDate()
            else -> OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDate()
        }
    } catch (_: DateTimeException) { null }
    catch (_: NumberFormatException) { null }
}

private class MovieRelease(val day: LocalDate, val label: String, val item: SourceMediaItem,
    val source: InstalledExtensionSource, val account: AccountScope)

private suspend fun releases(row: SourceLibraryEntry, account: AccountScope, adultFilter: Boolean,
    category: String, zone: ZoneId): List<MovieRelease> {
    AppGraph.requireReadingAccount(account)
    val saved = requireNotNull(AppGraph.sourceLibrary.open(account, row.ref))
    val source = AppGraph.sourceSessions.installedSources(account.profileId).single {
        it.ownerKey == saved.ownerKey && sourceLibrarySourceMatches(it, row.ref)
    }
    fun current() {
        check(SettingsStore.extensionSourceChoices.value?.disabled?.contains(source.ownerKey) == false &&
            SettingsStore.contentAvailability.value.moviesAndTv && SettingsStore.hideAdultContent.value == adultFilter)
    }
    current()
    val route = "movie-releases:${source.ownerKey}"
    val detail = AppGraph.sourceCatalog.detail(source.ownerKey, route, saved.item, category)
    check(detail.item.ref.target == row.ref.target && (!adultFilter || detail.item.isAdult == false))
    current()
    val units = detail.units ?: AppGraph.sourceCatalog.units(source.ownerKey, route, detail.item, category)
    current()
    AppGraph.requireReadingAccount(account)
    return units.mapNotNull { unit ->
        if (unit.media.target != row.ref.target || unit.profileId != account.profileId ||
            unit.configurationSha256 != detail.item.configurationSha256) return@mapNotNull null
        val day = movieReleaseDay(unit.date, zone) ?: return@mapNotNull null
        val label = listOfNotNull(detail.item.title, movieUnitLabel(unit), unit.unavailable).distinct().joinToString(" · ")
        MovieRelease(day, label, detail.item, source, account)
    }
}

@Composable
internal fun MovieReleaseScreen(selection: ContentSelection, onSearch: () -> Unit, onVideo: () -> Unit) {
    val active by Profiles.activeId.collectAsState()
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    val profile = active ?: "default"
    val adultFilter by SettingsStore.hideAdultContent.collectAsState()
    val dub by SettingsStore.preferDub.collectAsState()
    val choices by SettingsStore.extensionSourceChoices.collectAsState()
    val registry by AppGraph.sourceRegistry.changes.collectAsState()
    val configuration by SettingsStore.extensionConfigurationRevision.collectAsState()
    val native by AppGraph.nativeSourcePreferences.configurationChanges.collectAsState()
    val incognito by IncognitoMode.active.collectAsState()
    val account by produceState<AccountScope?>(null, profile, revision) {
        try { value = AppGraph.mediaDatabase.accountScope(profile) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { value = null }
    }
    val current = account?.takeIf { it.profileId == profile }
    if (current == null) {
        MidnightQuietAction("Search titles", onSearch)
        return
    }
    key(selection, current, adultFilter, dub, choices, registry, configuration, native, incognito) {
        ReleasePage(current, selection, adultFilter, if (dub) "dub" else "sub", onSearch, onVideo)
    }
}

@Composable
private fun ReleasePage(account: AccountScope, selection: ContentSelection, adultFilter: Boolean,
    category: String, onSearch: () -> Unit, onVideo: () -> Unit) {
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    var offsets by remember { mutableStateOf(listOf(0)) }
    var page by remember { mutableStateOf<SourceLibraryPage?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<MovieRelease?>(null) }
    var worker by remember { mutableStateOf<Job?>(null) }
    var rows by remember { mutableStateOf<List<MovieRelease>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var upcoming by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val dates = remember(rows, upcoming, today) {
        val filtered = rows.filter { (it.day >= today) == upcoming }
        if (upcoming) filtered.sortedBy { it.day } else filtered.sortedByDescending { it.day }
    }
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    LaunchedEffect(offsets, retry, revision) {
        try {
            val updated = AppGraph.sourceLibrary.page(account, offset = offsets.last(), limit = 10,
                hideAdult = adultFilter, selection = selection)
            if (updated.entries != page?.entries) {
                worker?.cancel()
                rows = emptyList()
                notice = null
            }
            page = updated
            failed = false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { worker?.cancel(); page = null; rows = emptyList(); failed = true }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) worker?.cancel()
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer); worker?.cancel() }
    }
    selected?.let { release ->
        SourceBrowseDialog(release.source, { selected = null }, onVideoReady = onVideo,
            initialItem = release.item, initialAccount = release.account, selection = selection)
    }
    fun checkPage(entries: List<SourceLibraryEntry>) {
        if (worker != null || entries.isEmpty()) return
        worker = scope.launch(start = CoroutineStart.LAZY) {
            val foreground = SourceForegroundStatus.enter()
            try {
                val collected = mutableListOf<MovieRelease>()
                var undated = 0
                var errors = 0
                for ((index, entry) in entries.withIndex()) {
                    ensureActive()
                    notice = "Checking ${index + 1} of ${entries.size} · ${entry.title}"
                    try {
                        val releases = withTimeoutOrNull(20_000) { releases(entry, account, adultFilter, category, zone) }
                        if (releases == null) errors++ else if (releases.isEmpty()) undated++ else collected += releases
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { errors++ }
                }
                ensureActive()
                rows = collected
                upcoming = collected.any { it.day >= today }
                notice = "${collected.size} dated releases · $undated titles without dates · $errors could not be checked"
            } catch (cancelled: CancellationException) {
                notice = "Check cancelled"
                throw cancelled
            } finally { foreground.close(); worker = null }
        }
        worker?.start()
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp, 24.dp, 24.dp,
        LocalAppChromeBottomInset.current + 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("Release calendar", style = MaterialTheme.typography.headlineLarge) }
        item { Text("Check dates for saved movies and shows on this page. Each title goes only to its original source. Some sources don’t provide dates.") }
        item { MidnightQuietAction("Search titles", onSearch) }
        if (failed) item { MidnightQuietAction("Retry loading My List", { retry++ }) }
        else if (page == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        page?.let { saved ->
            item {
                if (saved.entries.isEmpty()) Text("No saved titles on this page. Add a movie or series to My List to check its dates.")
                else {
                    Text(saved.entries.joinToString(" · ") { it.title }, style = MaterialTheme.typography.bodyMedium)
                    if (worker == null) MidnightFilledAction("Check ${saved.entries.size} saved titles", { checkPage(saved.entries) })
                    else MidnightQuietAction("Cancel check", { worker?.cancel() })
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (offsets.size > 1) item { MidnightQuietAction("Previous page", { offsets = offsets.dropLast(1); page = null }, enabled = worker == null) }
                    saved.nextOffset?.let { next -> item {
                        MidnightQuietAction("Next page", { offsets = offsets + next; page = null }, enabled = worker == null)
                    } }
                }
            }
        }
        notice?.let { item { Text(it) } }
        if (rows.isNotEmpty()) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(upcoming, { upcoming = true }, { Text("Upcoming") }, modifier = Modifier.focusHighlight())
                    FilterChip(!upcoming, { upcoming = false }, { Text("Past") }, modifier = Modifier.focusHighlight())
                }
            }
            if (dates.isEmpty()) item { Text("No releases in this period.") }
            items(dates) { release ->
                MidnightSettingRow(release.label, description = release.day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)),
                    onClick = { selected = release }, enabled = worker == null)
            }
        }
    }
}
