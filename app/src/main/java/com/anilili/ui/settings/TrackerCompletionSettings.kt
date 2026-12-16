package com.anilili.ui.settings

import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.anilili.data.auth.AccountService
import com.anilili.data.auth.AccountAdoption
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.dialogs.MidnightSettingSwitchRow
import com.anilili.ui.dialogs.MidnightSettingRow
import com.anilili.ui.dialogs.MidnightConfirmDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun TrackerCompletionSettingRow(service: AccountService, connected: Boolean) {
    val checked by (if (service == AccountService.ANILIST) SettingsStore.aniListCompletion else SettingsStore.malCompletion).collectAsState()
    val master by SettingsStore.autoSyncAniList.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(service) { mutableStateOf(false) }
    MidnightSettingSwitchRow("Send completions to ${service.label}", checked = checked,
        description = if (!connected) "Connect ${service.label} to enable completion updates"
            else if (!master) "Enable Sync episode progress above to choose this destination"
            else "Send eligible watched episodes independently. Exact playback positions stay in Anilife.",
        enabled = connected && master && !busy, busy = busy,
        onCheckedChange = { enabled ->
            if (!busy) {
                val profile = Profiles.storageProfileId
                busy = true
                scope.launch {
                    try { SettingsStore.setTrackerCompletion(service, enabled, profile) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        DiagnosticsLog.throwable("Tracker completion preference did not finish", error)
                        Toast.makeText(context, "The completion preference could not be saved. Try again.", Toast.LENGTH_LONG).show()
                    } finally { busy = false }
                }
            }
        })
}

@Composable
internal fun TrackerDisconnectSettingRow(service: AccountService, onDisconnected: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember(service) { mutableStateOf(false) }
    var busy by remember(service) { mutableStateOf(false) }
    MidnightSettingRow("Disconnect ${service.label}", description = "Keep local progress and the other provider connection",
        onClick = { if (!busy) confirm = true })
    if (confirm) MidnightConfirmDialog("Accounts & sync", "Disconnect ${service.label}?",
        "This removes only this provider's login. Local progress, downloads and other connections are kept. Pending updates stay available for account review.",
        "Disconnect", onConfirm = {
            if (!busy) {
                val profile = Profiles.storageProfileId
                busy = true
                scope.launch {
                    try { Profiles.withActiveProfile(profile) { AccountAdoption.logout(service) }; confirm = false; onDisconnected() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        DiagnosticsLog.throwable("Provider disconnect did not finish", error)
                        Toast.makeText(context, "The provider could not be disconnected. Try again.", Toast.LENGTH_LONG).show()
                    } finally { busy = false }
                }
            }
        }, onDismiss = { if (!busy) confirm = false }, destructive = true, confirmEnabled = !busy, dismissEnabled = !busy)
}
