package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.settings.ProviderFallback
import com.anilili.data.settings.SettingsStore
import com.anilili.ui.dialogs.*

@Composable
internal fun ProviderFallbackSetting() {
    val current by SettingsStore.providerFallback.collectAsState()
    var picking by remember { mutableStateOf(false) }
    var consent by remember { mutableStateOf(false) }
    MidnightSettingRow(
        title = "Playback fallback",
        description = current.description,
        value = current.label,
        onClick = { picking = true },
    )
    if (picking) MidnightDialogHost(onDismiss = { picking = false }) {
        MidnightModalTitle("Streaming", "Playback fallback", "When the current provider runs out of streams")
        ProviderFallback.entries.forEach { mode ->
            MidnightQuietAction(if (mode == current) "${mode.label} · Selected" else mode.label, {
                picking = false
                if (mode == ProviderFallback.AUTOMATIC && mode != current) consent = true
                else SettingsStore.setProviderFallback(mode)
            })
            Text(mode.description, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
        }
    }
    if (consent) MidnightConfirmDialog("Playback fallback", "Allow automatic searches?",
        "After a playback failure, AniLife may send the title and episode to another enabled provider you previously confirmed. Each provider uses its own account. You can change this in Sources.",
        "Allow automatic searches", {
            SettingsStore.setProviderFallback(ProviderFallback.AUTOMATIC)
            consent = false
        }, { consent = false }, destructive = false)
}
