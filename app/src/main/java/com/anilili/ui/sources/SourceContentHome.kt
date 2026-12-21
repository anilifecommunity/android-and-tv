package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anilili.data.model.MediaKind
import com.anilili.data.extensions.SourceMediaItem
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.ComicFormat
import com.anilili.data.settings.MenuLanguage
import com.anilili.data.settings.SettingsStore
import com.anilili.ui.adaptive.TvFocusTarget
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.adaptive.tvFocusTarget
import com.anilili.ui.components.LocalAppChromeBottomInset
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun ContentMode.label(language: MenuLanguage): String = when (this) {
    ContentMode.ANIME -> "Anime"
    ContentMode.MOVIE_TV -> if (language.usesSpanish()) "Películas y TV" else "Movies & TV"
    ContentMode.COMICS -> if (language.usesSpanish()) "Cómics" else "Comics"
}

internal fun ComicFormat.label(): String = name.lowercase().replaceFirstChar { it.uppercase() }

/** Home renders one selected provider's real title rows; Search retains explicit source scope. */
@Composable
internal fun SourceContentHome(selection: ContentSelection, onSources: () -> Unit, onVideo: () -> Unit,
    primaryFocus: TvFocusTarget? = null, search: Boolean = false, onSearch: (() -> Unit)? = null, vm: SourcesViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    val choices by SettingsStore.extensionSourceChoices.collectAsState()
    val homeChoices by SettingsStore.sourceHomeChoices.collectAsState()
    val language by SettingsStore.menuLanguage.collectAsState()
    val activeProfile by Profiles.activeId.collectAsState()
    val profile = activeProfile ?: "default"
    val rows = remember(state.items, selection) { state.items.filter { it.installation != null && it.supportsContent(selection) } }
    val available = remember(rows, choices, state.profileId, profile) {
        if (state.profileId != profile || choices == null) emptyList() else rows.filter {
            it.installation?.active == true && it.key !in requireNotNull(choices).disabled
        }.sortedBy { choices?.priority?.indexOf(it.key)?.takeIf { rank -> rank >= 0 } ?: Int.MAX_VALUE }
    }
    val selected = available.firstOrNull { it.key == homeChoices[selection.mode] } ?: available.firstOrNull()
    var browsing by rememberSaveable(profile, selection) { mutableStateOf<String?>(null) }
    var library by rememberSaveable(profile, selection) { mutableStateOf(false) }
    var sourcePicker by rememberSaveable(profile, selection.mode) { mutableStateOf(false) }
    var openedItem by remember(profile, selection, selected?.key) { mutableStateOf<SourceMediaItem?>(null) }
    var saving by remember(profile) { mutableStateOf(false) }
    var message by remember(profile) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    if (library) SourceLibraryDialog({ library = false }, onVideo, contentSelection = selection)
    available.firstOrNull { it.installation?.ownerKey == browsing }
        ?.installation?.let { source ->
            SourceBrowseDialog(source, { browsing = null }, onVideoReady = onVideo, selection = selection)
        }
    openedItem?.let { item -> selected?.installation?.let { source ->
        SourceBrowseDialog(source, { openedItem = null }, onVideoReady = onVideo, initialItem = item, selection = selection)
    } }
    if (sourcePicker) MidnightModal(onDismiss = { if (!saving) sourcePicker = false }) {
        MidnightModalTitle("Home catalogue", "${selection.mode.label(language)} · this profile", null)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(available, key = { it.key }) { row ->
                MidnightChoiceRow(row.name, selected = row.key == selected?.key, enabled = !saving, onSelect = {
                    if (!saving) {
                        saving = true; message = null
                        scope.launch {
                            try { SettingsStore.setSourceHomeChoice(selection.mode, row.key, profile); sourcePicker = false }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { message = "The catalogue choice could not be saved. Your previous choice is retained." }
                            finally { saving = false }
                        }
                    }
                })
            }
        }
        message?.let { MidnightInlineNotice(it) }
        MidnightFilledAction("Done", { sourcePicker = false }, enabled = !saving)
    }
    val header: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (search) "Search · ${selection.mode.label(language)}" else selection.mode.label(language), style = MaterialTheme.typography.headlineLarge)
            if (search) Text("Choose an installed source, then search its titles.")
            if (selection.comicFormat != null && selection.mode == ContentMode.COMICS)
                Text("Format filters use declared classifications. Unclassified reading titles remain available in Comics with All selected.")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                item { MidnightQuietAction("Sources", { if (!saving) onSources() }, modifier = Modifier.tvFocusTarget(primaryFocus), enabled = !saving) }
                onSearch?.let { action -> item { MidnightQuietAction("Search titles", action, enabled = !saving) } }
                item { MidnightQuietAction("Source library", { if (!saving) library = true }, enabled = !saving) }
                if (!search && selected != null) item {
                    MidnightQuietAction("Catalogue: ${selected.name}", { sourcePicker = true }, enabled = !saving)
                }
            }
            if (selection.mode == ContentMode.MOVIE_TV || selection.mode == ContentMode.COMICS) {
                val filters = if (selection.mode == ContentMode.COMICS) listOf(selection.copy(comicFormat = null) to "All") +
                    ComicFormat.entries.map { selection.copy(comicFormat = it) to it.label() }
                else listOf(null to "All", MediaKind.MOVIE to "Movies", MediaKind.TV to "TV").map { (kind, label) -> selection.copy(streamingKind = kind) to label }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(filters) { (filter, label) ->
                        FilterChip(selection == filter, {
                            if (!saving) {
                                saving = true; message = null
                                scope.launch {
                                    try { SettingsStore.setContentSelection(filter, profile) }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { message = "The content filter could not be saved. Your previous choice is retained." }
                                    finally { saving = false }
                                }
                            }
                        }, { Text(label) }, enabled = !saving, modifier = Modifier.focusHighlight())
                    }
                }
            }
            if (state.loading || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.loading) Text("Loading installed sources…")
            if (saving) Text("Saving content preferences…")
            message?.let { MidnightInlineNotice(it) }
            state.message?.let { MidnightInlineNotice(it) }
            if (!state.loading && available.isEmpty()) Text("No enabled installed sources are available for this view. Open Sources to review packages and repositories.")
        }
    }
    val source = selected?.installation
    if (!search && source != null) {
        key(profile, selection, source.ownerKey) {
            SourceHomeFeed(source, profile, selection, state.inventoryRevision,
                enabled = !saving && !library && !sourcePicker && openedItem == null && browsing == null,
                header = header, onSelect = { item -> if (item.profileId == profile) openedItem = item })
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 24.dp,
        bottom = LocalAppChromeBottomInset.current + 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { header() }
        items(if (state.profileId == profile) rows else emptyList(), key = { it.key }) { row ->
            val enabled = choices?.disabled?.contains(row.key) == false && row.installation?.active == true
            MidnightSettingRow(row.name, onClick = { if (!saving && enabled) browsing = row.installation?.ownerKey }, enabled = enabled && !saving,
                description = when {
                    saving -> "Saving content filter"
                    choices == null -> "Loading source settings"
                    choices?.disabled?.contains(row.key) == true -> "Disabled. Enable this source in Sources to browse it."
                    row.installation?.active != true -> "Unavailable. Review this source's status in Sources."
                    row.kinds.isEmpty() -> "Installed · catalogue content will be checked when opened"
                    else -> "Installed · open catalogue"
                })
        }
    }
}
