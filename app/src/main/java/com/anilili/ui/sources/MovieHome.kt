package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.extensions.InstalledExtensionSource
import com.anilili.data.library.*
import com.anilili.data.model.MediaKind
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.VideoPosition
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.adaptive.TvFocusTarget
import com.anilili.ui.dialogs.MidnightInlineNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun movieContinueLabel(kind: MediaKind, mark: VideoPosition?): String? = when {
    mark == null || mark.positionMs <= 0 -> null
    mark.completed -> if (kind == MediaKind.TV) "View episodes" else null
    else -> "Resume · ${movieTimeLabel(mark.positionMs)}"
}

private class ContinueMovie(val row: SourceLibraryEntry, val position: VideoPosition, val label: String)
internal class ContinueTarget(val account: AccountScope, val source: InstalledExtensionSource,
    val saved: SavedSourceItem, val unitId: String?)

internal suspend fun openSavedMovie(account: AccountScope, row: SourceLibraryEntry, adultFilter: Boolean,
    resume: Boolean): ContinueTarget {
    AppGraph.requireReadingAccount(account)
    val saved = requireNotNull(AppGraph.sourceLibrary.open(account, row.ref))
    check((!resume || saved.unitId == row.unitId) && (!adultFilter || saved.item.isAdult == false))
    val source = AppGraph.sourceSessions.installedSources(account.profileId).single {
        it.ownerKey == saved.ownerKey && sourceLibrarySourceMatches(it, row.ref)
    }
    AppGraph.requireReadingAccount(account)
    check(SettingsStore.hideAdultContent.value == adultFilter && SettingsStore.contentAvailability.value.moviesAndTv &&
        SettingsStore.extensionSourceChoices.value?.disabled?.contains(saved.ownerKey) == false)
    return ContinueTarget(account, source, saved, saved.unitId.takeIf { resume })
}

/** This shelf uses only local history. Opening a card explicitly contacts its original provider. */
@Composable
internal fun MovieHome(selection: ContentSelection, onSources: () -> Unit, onSearch: () -> Unit,
    onVideo: () -> Unit, primaryFocus: TvFocusTarget?) {
    val privateMode by IncognitoMode.active.collectAsState()
    val profile by Profiles.activeId.collectAsState()
    val adultFilter by SettingsStore.hideAdultContent.collectAsState()
    val choices by SettingsStore.extensionSourceChoices.collectAsState()
    val registry by AppGraph.sourceRegistry.changes.collectAsState()
    val configuration by SettingsStore.extensionConfigurationRevision.collectAsState()
    Column(Modifier.fillMaxSize()) {
        if (!privateMode) key(profile, selection, adultFilter, choices, registry, configuration) {
            MovieContinueRow(profile ?: "default", selection, adultFilter, onVideo)
        }
        Box(Modifier.weight(1f)) { SourceContentHome(selection, onSources, onVideo, primaryFocus, onSearch = onSearch) }
    }
}

@Composable
private fun MovieContinueRow(profile: String, selection: ContentSelection, adultFilter: Boolean, onVideo: () -> Unit) {
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    var cards by remember { mutableStateOf<List<ContinueMovie>>(emptyList()) }
    var account by remember { mutableStateOf<AccountScope?>(null) }
    var selected by remember { mutableStateOf<ContinueTarget?>(null) }
    var opening by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(revision) {
        try {
            val captured = AppGraph.mediaDatabase.accountScope(profile)
            if (account != captured) { cards = emptyList(); selected = null; account = captured }
            val history = AppGraph.sourceLibrary.page(captured, limit = 30, hideAdult = adultFilter,
                history = true, selection = selection)
            val items = mutableListOf<ContinueMovie>()
            for (row in history.entries.sortedByDescending { it.watchedAt }) {
                val id = row.unitId ?: continue
                val mark = AppGraph.videoProgress.get(captured, row.ref, id) ?: continue
                val label = movieContinueLabel(row.ref.kind, mark) ?: continue
                items.add(ContinueMovie(row, mark, label))
                if (items.size == 10) break
            }
            AppGraph.requireReadingAccount(captured)
            cards = items
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { cards = emptyList(); selected = null; account = null }
    }
    selected?.let { target ->
        SourceBrowseDialog(target.source, { selected = null }, onVideoReady = onVideo, initialItem = target.saved.item,
            initialAccount = target.account, initialUnitId = target.unitId, selection = selection, reconnectSaved = target.saved)
    }
    if (cards.isEmpty()) return
    val current = account ?: return
    LazyRow(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(cards, key = { "${it.row.ref.kind}:${it.row.ref.mediaKey}" }) { card ->
            OutlinedCard(onClick = {
                if (opening) return@OutlinedCard
                opening = true
                error = false
                scope.launch {
                    try {
                        val opened = openSavedMovie(current, card.row, adultFilter, resume = !card.position.completed)
                        if (!IncognitoMode.on) selected = opened
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = true }
                    finally { opening = false }
                }
            }, enabled = !opening, modifier = Modifier.width(222.dp).focusHighlight()) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(card.row.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(card.label, style = MaterialTheme.typography.bodySmall)
                    if (!card.position.completed && card.position.durationMs > 0)
                        LinearProgressIndicator(progress = { (card.position.positionMs.toFloat() / card.position.durationMs).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                }
            }
        }
    }
    if (error) MidnightInlineNotice("Can’t open this title. Check its source in My List.")
}
