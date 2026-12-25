package com.anilili.ui.sources

import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anilili.data.extensions.*
import com.anilili.data.settings.ProviderFallback
import com.anilili.data.settings.SettingsStore
import com.anilili.playback.SourceVideoState
import com.anilili.playback.recoveryTime
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.*

@Composable
internal fun SourceRecoveryDialog(
    video: SourceVideoState,
    position: Long,
    retry: () -> Unit,
    dismiss: () -> Unit,
    inventory: SourcesViewModel = viewModel(),
) {
    val state by inventory.state.collectAsState()
    val mode by SettingsStore.providerFallback.collectAsState()
    val choices by SettingsStore.extensionSourceChoices.collectAsState()
    val scope = rememberCoroutineScope()
    val recovery = remember(video) { SourceRecovery(video) }
    val providers = remember(state, choices, video, mode) {
        if (state.profileId != video.account.profileId || mode == ProviderFallback.DISABLED) emptyList()
        else state.items.filter { item ->
            item.installation?.active == true && item.key != video.result.authority.installation.ownerKey &&
                video.unit.media.kind in item.kinds && choices?.disabled?.contains(item.key) == false
        }.sortedBy { item -> choices?.priority?.indexOf(item.key)?.takeIf { it >= 0 } ?: Int.MAX_VALUE }
    }
    var source by remember { mutableStateOf<InstalledExtensionSource?>(null) }
    var results by remember { mutableStateOf<List<SourceMediaItem>?>(null) }
    var title by remember { mutableStateOf<RecoveryTitle?>(null) }
    var episode by remember { mutableStateOf<SourceMediaUnit?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var triedAutomatic by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }

    fun request(block: suspend () -> Unit) {
        if (working) return
        working = true
        message = null
        scope.launch {
            try {
                withTimeout(30_000) { block() }
            } catch (_: TimeoutCancellationException) {
                message = "The provider timed out. Retry or choose another source."
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                message = "This source changed. Choose another provider."
            } catch (_: Exception) {
                message = "Could not open this source. Check its settings or try another provider."
            } finally { working = false }
        }
    }

    LaunchedEffect(state.loading, providers, mode) {
        if (!triedAutomatic && mode == ProviderFallback.AUTOMATIC && providers.isNotEmpty() && !working) {
            triedAutomatic = true
            request {
                if (!recovery.automatic(providers.mapNotNull { it.installation }, position))
                    message = "Confirm the title and episode before switching."
            }
        }
    }

    val selected = source
    val titles = results
    val detail = title
    val unit = episode
    val back = {
        message = null
        when {
            working -> dismiss()
            unit != null -> episode = null
            detail != null -> title = null
            titles != null -> { results = null; source = null }
            else -> dismiss()
        }
    }
    MidnightDialogHost(onDismiss = back) {
        MidnightModalTitle("Playback interrupted", video.title,
            listOfNotNull(video.unit.title, recoveryTime(position)).joinToString(" · "))
        message?.let { Text(it) }
        when {
            working -> LinearProgressIndicator()
            selected == null || titles == null -> {
                MidnightQuietAction("Retry this stream", retry)
                if (mode != ProviderFallback.DISABLED) {
                    when {
                        state.loading -> LinearProgressIndicator()
                        providers.isEmpty() -> Text("No other compatible providers are enabled. Manage them in Sources.")
                        else -> Text("Choose a provider to search for this title.")
                    }
                    providers.forEach { item ->
                        MidnightQuietAction(item.name, {
                            triedAutomatic = true
                            request {
                                val found = recovery.search(requireNotNull(item.installation))
                                source = item.installation
                                results = found
                            }
                        })
                    }
                }
            }
            detail == null -> {
                Text(if (titles.isEmpty()) "No matching titles on ${selected.name}." else "Choose the correct edition on ${selected.name}.")
                titles.forEach { item ->
                    MidnightQuietAction(listOfNotNull(item.title, item.ref.format, item.dubBadge).joinToString(" · "), {
                        request {
                            val found = recovery.episodes(selected, item)
                            val index = found.units.indexOfFirst { it.season == video.unit.season && it.ordinal == video.unit.ordinal }
                            page = index.coerceAtLeast(0) / 20
                            title = found
                        }
                    })
                }
            }
            unit == null -> {
                Text(detail.detail.item.title)
                if (detail.units.isEmpty()) Text("No playable episodes found.")
                if (page > 0) MidnightQuietAction("Previous 20", { page-- })
                detail.units.drop(page * 20).take(20).forEach { option ->
                    val label = listOfNotNull(option.season?.let { "S$it" }, option.ordinal?.let { "E$it" }, option.title)
                    MidnightQuietAction(label.joinToString(" · "), { episode = option })
                }
                if (detail.units.size > (page + 1) * 20) MidnightQuietAction("Next 20", { page++ })
            }
            else -> {
                Text("${selected.name} · ${detail.detail.item.title} · ${unit.title}")
                Text("Confirm this is the same episode or movie edition. Your original history stays separate.")
                if (position > 0) MidnightQuietAction("Resume at ${recoveryTime(position)}", {
                    request { recovery.switch(selected, detail, unit, position) }
                })
                MidnightQuietAction("Start over", { request { recovery.switch(selected, detail, unit, 0) } })
            }
        }
        MidnightQuietAction(if (working) "Cancel" else "Back", back)
    }
}
