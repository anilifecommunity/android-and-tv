package com.anilili.ui.sources

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.anilili.data.AppGraph
import com.anilili.data.library.*
import com.anilili.data.model.MediaKind
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.random.Random

/** Reservoir sampling gives every eligible saved title an equal chance without retaining the library. */
internal suspend fun pickSavedMovie(previous: SourceLibraryEntry?, random: Random = Random.Default,
    read: suspend (Int) -> SourceLibraryPage): SourceLibraryEntry? {
    var offset = 0
    var count = 0
    var pick: SourceLibraryEntry? = null
    var onlyPrevious: SourceLibraryEntry? = null
    do {
        yield()
        val page = read(offset)
        for (row in page.entries) {
            if (row.ref.kind !in setOf(MediaKind.MOVIE, MediaKind.TV) || !row.saved) continue
            if (row.ref.target == previous?.ref?.target) onlyPrevious = row
            else if (random.nextInt(++count) == 0) pick = row
        }
        offset = page.nextOffset?.takeIf { it > offset } ?: break
    } while (true)
    return pick ?: onlyPrevious
}

@Composable
internal fun MovieRandomDialog(selection: ContentSelection, onDismiss: () -> Unit,
    onSearch: () -> Unit, onVideo: () -> Unit) {
    val active by Profiles.activeId.collectAsState()
    val adultFilter by SettingsStore.hideAdultContent.collectAsState()
    val choices by SettingsStore.extensionSourceChoices.collectAsState()
    val registry by AppGraph.sourceRegistry.changes.collectAsState()
    val config by SettingsStore.extensionConfigurationRevision.collectAsState()
    val revision by AppGraph.mediaDatabase.libraryChanges.collectAsState()
    key(active, adultFilter, choices, registry, config, selection) {
        val scope = rememberCoroutineScope()
        var watchlist by remember { mutableStateOf(true) }
        var refresh by remember { mutableIntStateOf(0) }
        var loading by remember { mutableStateOf(true) }
        var error by remember { mutableStateOf<String?>(null) }
        var pick by remember { mutableStateOf<SourceLibraryEntry?>(null) }
        var account by remember { mutableStateOf<AccountScope?>(null) }
        var target by remember { mutableStateOf<ContinueTarget?>(null) }
        LaunchedEffect(revision, watchlist, refresh) {
            loading = true
            error = null
            try {
                val captured = AppGraph.mediaDatabase.accountScope(active ?: "default")
                if (account != captured) { pick = null; target = null }
                account = captured
                val chosen = pickSavedMovie(pick) { offset ->
                    AppGraph.sourceLibrary.page(captured, offset = offset, selection = selection,
                        status = if (watchlist) "PLANNING" else null, hideAdult = adultFilter)
                }
                AppGraph.requireReadingAccount(captured)
                pick = chosen
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { pick = null; error = "Could not read My List." }
            finally { loading = false }
        }
        val opened = target
        if (opened != null) {
            SourceBrowseDialog(opened.source, { target = null }, onVideoReady = { onDismiss(); onVideo() },
                initialItem = opened.saved.item, initialAccount = opened.account,
                selection = selection, reconnectSaved = opened.saved)
        } else MidnightDialogHost(onDismiss = onDismiss, header = {
            Text(if (watchlist) "Random pick · Watchlist" else "Random pick · My List",
                style = MaterialTheme.typography.titleLarge)
        }) {
            val row = pick
            val captured = account
            error?.let { MidnightInlineNotice(it) }
            if (loading) Text("Choosing a title…")
            else if (row == null || captured == null) {
                if (error == null) Text("No saved titles match this filter. Save a movie or a series to get a pick.")
                MidnightQuietAction("Search titles", onSearch)
            } else {
                Text(row.title, style = MaterialTheme.typography.headlineSmall)
                Text(if (row.ref.kind == MediaKind.MOVIE) "Movie" else "TV series")
                MidnightFilledAction("View details", {
                    if (!loading) {
                        loading = true
                        scope.launch {
                            try { target = openSavedMovie(captured, row, adultFilter, resume = false) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "Check the original source in My List." }
                            finally { loading = false }
                        }
                    }
                })
                MidnightQuietAction("Pick again", { refresh++ })
            }
            MidnightQuietAction(if (watchlist) "Choose from My List" else "Choose from Watchlist",
                { watchlist = !watchlist }, enabled = !loading)
            MidnightQuietAction("Close", onDismiss)
        }
    }
}
