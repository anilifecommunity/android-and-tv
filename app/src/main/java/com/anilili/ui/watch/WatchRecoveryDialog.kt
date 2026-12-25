package com.anilili.ui.watch

import androidx.compose.runtime.*
import com.anilili.data.ProviderCatalog
import com.anilili.data.settings.ProviderFallback
import com.anilili.data.settings.SettingsStore
import com.anilili.playback.recoveryTime
import com.anilili.ui.dialogs.*

@Composable
internal fun WatchRecoveryDialog(
    data: WatchData,
    position: Long,
    recover: (WatchSourceOption, Long) -> Unit,
    dismiss: () -> Unit,
) {
    val mode by SettingsStore.providerFallback.collectAsState()
    val disabled by SettingsStore.disabledProviders.collectAsState()
    var selected by remember(data.playbackGeneration, data.current.number) { mutableStateOf<WatchSourceOption?>(null) }
    val options = data.sourceOptions.filter {
        it.hasCurrentEpisode && it.provider != data.provider && it.category == data.category &&
            it.provider !in disabled && mode != ProviderFallback.DISABLED
    }
    val target = selected?.takeIf { it in options }
    MidnightDialogHost(onDismiss = { if (target != null) selected = null else dismiss() }) {
        if (target == null) {
            MidnightModalTitle("Playback interrupted", data.seriesTitle,
                "Episode ${data.current.displayNumber} · ${ProviderCatalog.label(data.provider)}")
            data.notice?.let { androidx.compose.material3.Text(it) }
            MidnightQuietAction("Retry this provider", {
                recover(WatchSourceOption(data.provider, data.category, true, data.episodes.size, data.sourceVariant), position)
            })
            if (options.isNotEmpty()) {
                MidnightModalTitle("Other providers", "Choose a source", "Check the episode and audio before resuming.")
                options.forEach { option ->
                    val label = ProviderCatalog.label(option.provider) + " · " + option.variant.label
                    MidnightQuietAction(if (option.recentlyFailed) "$label · Failed recently" else label, { selected = option })
                }
            }
            MidnightQuietAction("Back to player", dismiss)
        } else {
            MidnightModalTitle("Confirm the same episode", ProviderCatalog.label(target.provider),
                "${data.seriesTitle} · Episode ${data.current.displayNumber} · ${target.variant.label}")
            if (position > 0) MidnightQuietAction("Resume at ${recoveryTime(position)}", { recover(target, position) })
            MidnightQuietAction("Start over", { recover(target, 0) })
            MidnightQuietAction("Other providers", { selected = null })
        }
    }
}
