package com.anilili.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.auth.SimklAuthManager
import com.anilili.data.library.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.dialogs.*
import com.anilili.ui.theme.Midnight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun TrackerReviewSettingRow() {
    var visible by remember { mutableStateOf(false) }
    MidnightSettingRow(title = "Pending tracker updates", description = "Review updates waiting to be sent or matched to an account",
        onClick = { visible = true })
    if (visible) TrackerReviewDialog { visible = false }
}

private val LegacyProgressService.label: String get() = listService?.label ?: "Simkl"

private fun TrackerReviewItem.caption(): String = when (this) {
    is TrackerReviewItem.Episode -> "${delivery.target.service.label} · Episode ${delivery.event.progress} watched"
    is TrackerReviewItem.Choice -> "${intent.target.service.label} · " + when (intent.operation) {
        "saved" -> if (intent.value == "true") "Save title" else "Unsave title"
        "remove" -> "Remove from account"
        else -> "Move to " + when (intent.value) {
            "CURRENT" -> "Watching"; "REPEATING" -> "Rewatching"; "PLANNING" -> "Watchlist"
            "COMPLETED" -> "Completed"; "DROPPED" -> "Dropped"; else -> "On hold"
        }
    }
    is TrackerReviewItem.Older -> "Older tracker update"
}

private fun TrackerReviewItem.status(store: TrackerReviewStore): String = when (this) {
    is TrackerReviewItem.Episode -> when {
        store.connectedTarget(delivery.target.service) != delivery.target -> "Linked account needs review"
        !SettingsStore.autoSyncAniList.value -> "Automatic tracking is off"
        delivery.state == LegacyDeliveryState.UNMAPPED -> "Title matching needs attention"
        delivery.state == LegacyDeliveryState.RECONNECT -> "Reconnect the linked account"
        else -> "Waiting to send"
    }
    is TrackerReviewItem.Choice -> when {
        intent.state == LegacyIntentState.PREPARED -> "The earlier account action needs confirmation"
        store.connectedTarget(intent.target.service) != intent.target -> "Linked account needs review"
        intent.operation == "saved" && !SettingsStore.syncSavedToAniList.value -> "Saved-title sync is off"
        intent.state == LegacyIntentState.UNMAPPED -> "Title matching needs attention"
        intent.state == LegacyIntentState.RECONNECT -> "Reconnect the linked account"
        intent.state == LegacyIntentState.REJECTED -> "The service declined this change"
        else -> "Waiting to send"
    }
    is TrackerReviewItem.Older -> when (review.reason) {
        TrackerWorkReason.UNKNOWN_ORIGIN -> "Original account is unknown"
        TrackerWorkReason.INVALID_INPUT -> "This older update cannot be sent"
        TrackerWorkReason.UNMAPPED -> "Title matching needs attention"
        TrackerWorkReason.REJECTED -> "The service declined this change"
        else -> "Account review required"
    }
}

@Composable
private fun TrackerReviewDialog(onDismiss: () -> Unit) {
    val store = remember { AppGraph.trackerReview }
    val revision by store.changes.collectAsState(initial = 0L to 0L)
    val simklLogin by SimklAuthManager.loggedIn.collectAsState()
    val simklSignIn by SimklAuthManager.signIn.collectAsState()
    val automatic by SettingsStore.autoSyncAniList.collectAsState()
    val savedSync by SettingsStore.syncSavedToAniList.collectAsState()
    var group by remember { mutableStateOf(TrackerReviewGroup.EPISODES) }
    val cursors = remember(group) { mutableStateListOf<String?>(null) }
    val cursor = cursors.last()
    var page by remember { mutableStateOf<TrackerReviewPage?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf(false) }
    var showGroups by remember { mutableStateOf(false) }
    var selectedKey by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf<Pair<TrackerReviewPage, TrackerReviewItem>?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(group, cursor, revision, refresh, simklLogin, simklSignIn, automatic, savedSync) {
        loading = true
        try {
            val loaded = store.page(group, cursor)
            page = loaded
            if (loaded.items.none { it.key == selectedKey }) selectedKey = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            page = null; failure = true; message = "Updates could not be loaded. Check the active profile and storage, then refresh."
            DiagnosticsLog.throwable("Tracker update review could not load", error)
        } finally { loading = false }
    }
    fun act(snapshot: TrackerReviewPage, item: TrackerReviewItem, remove: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val changed = if (remove) store.discard(snapshot, item) else store.retry(snapshot, item)
                failure = false
                message = if (!changed) "The update changed. The list has been refreshed."
                    else if (remove) "Update discarded. Local progress was kept." else "Retry requested."
                selectedKey = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                failure = true; message = "The update could not be changed. Check storage, linked accounts and sync settings, then refresh."
                DiagnosticsLog.throwable("Tracker update review action failed", error)
            } finally { busy = false; refresh++ }
        }
    }
    MidnightDialogHost(onDismiss = onDismiss, canDismiss = !busy,
        header = { showClose -> MidnightMediaHeader("Accounts & sync", "Pending tracker updates",
            "Profile: ${Profiles.active?.name ?: "Guest"}", if (showClose && !busy) onDismiss else null) },
        footer = { MidnightDialogFooter(quietText = "Close", onQuiet = onDismiss, extraQuietText = "Refresh",
            onExtraQuiet = { refresh++ }, enabled = !busy) }) {
        MidnightSettingRow("Show", value = group.label, onClick = { if (!busy) showGroups = true },
            enabled = !busy, modifier = Modifier.midnightInitialFocus())
        Text("Discarding an update stops its retries and keeps local progress. Changes already applied to a service stay there.",
            style = MaterialTheme.typography.bodySmall, color = Midnight.Text2, modifier = Modifier.padding(vertical = 8.dp))
        if (group == TrackerReviewGroup.UNASSIGNED) MidnightInlineNotice("Unassigned older updates need explicit account review before sending.")
        if (loading) MidnightInlineNotice("Loading updates…")
        else if (page?.items?.isEmpty() == true) MidnightInlineNotice("No updates in this section.")
        val snapshot = page
        if (snapshot != null && !loading) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(snapshot.items, key = { it.key }) { item ->
                    MidnightSettingRow(item.title, description = "${item.caption()}\n${item.status(store)}",
                        onClick = { if (!busy) selectedKey = item.key }, enabled = !busy && !loading)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MidnightFilledAction("Previous", {
                    if (!busy && !loading && cursors.size > 1) { loading = true; cursors.removeAt(cursors.lastIndex) }
                }, enabled = cursors.size > 1 && !busy && !loading)
                MidnightFilledAction("Next", {
                    if (!busy && !loading) snapshot.next?.let { loading = true; cursors += it }
                }, enabled = snapshot.next != null && !busy && !loading)
            }
        }
        message?.let { MidnightInlineNotice(it, tone = if (failure) MidnightNoticeTone.ERROR else MidnightNoticeTone.INFO) }
    }
    if (showGroups) MidnightDialogHost(onDismiss = { showGroups = false },
        header = { close -> MidnightMediaHeader("Tracker updates", "Choose a section", null, if (close) ({ showGroups = false }) else null) }) {
        TrackerReviewGroup.entries.forEach { choice -> MidnightChoiceRow(choice.label, choice == group,
            onSelect = { group = choice; page = null; loading = true; selectedKey = null; showGroups = false }) }
    }
    val snapshot = page
    val selected = snapshot?.items?.firstOrNull { it.key == selectedKey }
    if (snapshot != null && selected != null) {
        val retry = store.canRetry(selected)
        MidnightDialogHost(onDismiss = { if (!busy) selectedKey = null }, canDismiss = !busy,
            header = { close -> MidnightMediaHeader("Tracker update", selected.title, selected.caption(), if (close && !busy) ({ selectedKey = null }) else null) },
            footer = { MidnightDialogFooter(quietText = "Back", onQuiet = { selectedKey = null }, enabled = !busy) }) {
            MidnightInlineNotice(selected.status(store))
            if (!retry) MidnightInlineNotice("Review the linked account or sync settings before sending this update.")
            MidnightFilledAction("Retry update", { act(snapshot, selected, false) }, enabled = retry && !busy,
                modifier = if (retry) Modifier.midnightInitialFocus() else Modifier)
            MidnightQuietAction("Discard update", { discard = snapshot to selected }, destructive = true, enabled = !busy,
                modifier = if (!retry) Modifier.midnightInitialFocus() else Modifier)
        }
    }
    discard?.let { (snapshot, item) -> MidnightConfirmDialog("Tracker update", "Discard this update?",
        "${item.title} · ${item.caption()}. Further retries will stop and local progress will be kept.", "Discard update",
        onConfirm = { discard = null; act(snapshot, item, true) }, onDismiss = { discard = null }, confirmEnabled = !busy, dismissEnabled = !busy) }
}
