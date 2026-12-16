package com.anilili.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.playback.ExternalPlaybackReturns
import com.anilili.playback.ExternalReturnReview
import com.anilili.ui.dialogs.*
import com.anilili.ui.theme.Midnight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ExternalResultSettingRow() {
    var visible by remember { mutableStateOf(false) }
    MidnightSettingRow("External-player results", description = "Review a returned position or end an unfinished handoff",
        onClick = { visible = true })
    if (visible) ExternalResultDialog { visible = false }
}

private fun externalClock(value: Long?): String = value?.takeIf { it >= 0 }?.let {
    val seconds = it / 1000
    "%d:%02d".format(seconds / 60, seconds % 60)
} ?: "Not reported"

@Composable
private fun ExternalResultDialog(onDismiss: () -> Unit) {
    val revision by ExternalPlaybackReturns.changes.collectAsState()
    var view by remember { mutableStateOf<ExternalReturnReview?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<Pair<ExternalReturnReview, Boolean>?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(revision, refresh) {
        loading = true
        try { view = ExternalPlaybackReturns.review() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            view = null; message = "The earlier handoff could not be loaded. Check storage and refresh."
            DiagnosticsLog.throwable("External result review could not load", error)
        } finally { loading = false }
    }
    fun act(snapshot: ExternalReturnReview, discard: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val changed = if (discard) ExternalPlaybackReturns.discard(snapshot) else ExternalPlaybackReturns.approve(snapshot)
                message = if (!changed) "The result or current position changed. Review the refreshed details again."
                    else if (discard) "Receipt cleared. Current local progress was kept."
                    else "The result was handled locally. No tracker update was created."
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                message = "The result remains available for review. Check storage and refresh before retrying."
                DiagnosticsLog.throwable("External result review action did not finish", error)
            } finally { confirm = null; busy = false; refresh++ }
        }
    }
    MidnightDialogHost(onDismiss = onDismiss, canDismiss = !busy,
        header = { close -> MidnightMediaHeader("Accounts & sync", "External-player results", null, if (close && !busy) onDismiss else null) },
        footer = { MidnightDialogFooter(quietText = "Close", onQuiet = onDismiss, extraQuietText = "Refresh",
            onExtraQuiet = { refresh++ }, enabled = !busy) }) {
        if (loading) MidnightInlineNotice("Loading the earlier handoff…")
        else {
            val snapshot = view
            if (snapshot == null) MidnightInlineNotice("No external-player result is waiting.")
            else if (snapshot.otherProfile) {
                MidnightInlineNotice(if (snapshot.removedProfile) "This handoff belongs to a removed profile. It can be cleared, but cannot be assigned here."
                    else "This handoff belongs to another profile. Switch to that profile to review it.")
                if (snapshot.canDiscard) MidnightQuietAction("Clear orphaned handoff", { confirm = snapshot to true }, destructive = true,
                    enabled = !busy, modifier = Modifier.midnightInitialFocus())
            } else {
                Text(snapshot.title, style = MaterialTheme.typography.titleMedium, color = Midnight.Text,
                    modifier = Modifier.padding(vertical = 8.dp))
                when {
                    snapshot.unreadable -> MidnightInlineNotice("This older receipt could not be read safely. It can be cleared without changing local progress.")
                    snapshot.applied -> MidnightInlineNotice("This result was already handled. Clear the leftover receipt to keep your current position.")
                    snapshot.session?.privateSession == true -> MidnightInlineNotice("A private handoff is still open. It can be ended without saving a position.")
                    snapshot.pending == null -> MidnightInlineNotice("The earlier player has not reported a result. Ending this handoff will ignore a later callback from it.")
                    else -> {
                        Text("Episode ${snapshot.session?.episodeNumber}\nReturned: ${externalClock(snapshot.outcome?.positionMs)}\n" +
                            "Current: episode ${snapshot.current?.history?.episodeNumber ?: "unknown"}, ${externalClock(snapshot.current?.history?.positionMs)}",
                            style = MaterialTheme.typography.bodyMedium, color = Midnight.Text2)
                        if (snapshot.outcome == null) MidnightInlineNotice("The player did not report a usable position or completion.")
                        if (snapshot.current?.watched == true) MidnightInlineNotice("Existing watched marks will be kept.")
                        if (snapshot.session?.origin == null) MidnightInlineNotice("The original profile is unknown. Apply only if this result belongs to you.")
                        MidnightInlineNotice("Applying is a local choice for ${snapshot.profileName}. It can replace this title's local Continue position and mark reported completion. It creates no tracker update.")
                    }
                }
                if (snapshot.canApply) MidnightFilledAction("Apply locally", { confirm = snapshot to false }, enabled = !busy,
                    modifier = Modifier.midnightInitialFocus())
                MidnightQuietAction(if (snapshot.applied) "Clear handled receipt" else "Discard handoff", { confirm = snapshot to true },
                    destructive = !snapshot.applied, enabled = !busy,
                    modifier = if (!snapshot.canApply) Modifier.midnightInitialFocus() else Modifier)
            }
        }
        message?.let { MidnightInlineNotice(it) }
    }
    confirm?.let { (snapshot, discard) ->
        val details = if (discard) "The earlier handoff will be forgotten. Your current local progress stays as it is. A later callback from that handoff will be ignored."
            else "${snapshot.title}, episode ${snapshot.session?.episodeNumber}, returned position ${externalClock(snapshot.outcome?.positionMs)}. " +
                "Apply to ${snapshot.profileName}? This can replace local Continue and apply reported completion. Existing watched marks stay. No tracker update will be created."
        MidnightConfirmDialog("External-player result", if (discard) "Clear this handoff?" else "Apply to this profile?", details,
            if (discard) "Clear handoff" else "Apply locally", onConfirm = { act(snapshot, discard) },
            onDismiss = { if (!busy) confirm = null }, destructive = discard && !snapshot.applied,
            confirmEnabled = !busy, dismissEnabled = !busy)
    }
}
