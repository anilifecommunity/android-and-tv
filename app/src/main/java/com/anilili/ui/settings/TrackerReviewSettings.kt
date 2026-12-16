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
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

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
    is TrackerReviewItem.Older -> review.receipt.payload.let { payload ->
        val value = payload["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
        when (payload["op"]?.jsonPrimitive?.contentOrNull) {
            "progress" -> value.toIntOrNull()?.takeIf { it > 0 }?.let { "Earlier episode count: $it" } ?: "Older tracker update"
            "saved" -> if (value == "true") "Earlier save" else "Earlier unsave"
            "status" -> "Earlier status: ${value.take(32)}"
            "remove" -> "Earlier removal from account"
            else -> "Older tracker update"
        }
    }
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
    var verifying by remember { mutableStateOf(false) }
    var verificationJob by remember { mutableStateOf<Job?>(null) }
    var accountChoices by remember { mutableStateOf<Pair<Pair<TrackerReviewPage, TrackerReviewItem>, List<LegacyProgressService>>?>(null) }
    var approval by remember { mutableStateOf<TrackerReviewApproval?>(null) }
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
    fun verify(snapshot: TrackerReviewPage, item: TrackerReviewItem, service: LegacyProgressService) {
        if (busy || verifying) return
        verifying = true
        verificationJob = scope.launch {
            try {
                val checked = store.reviewAccount(snapshot, item, service)
                currentCoroutineContext().ensureActive()
                approval = checked
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                failure = true; message = "The linked account could not be verified. Check the connection and sign-in, then review again."
                DiagnosticsLog.throwable("Tracker recipient verification failed", error)
            } finally { verifying = false }
        }
    }
    fun beginAccountReview(snapshot: TrackerReviewPage, item: TrackerReviewItem) {
        if (busy || verifying) return
        val choices = store.accountReviewServices(item).filter { store.connectedTarget(it) != null }
        if (choices.size == 1) verify(snapshot, item, choices.single())
        else if (choices.isNotEmpty()) accountChoices = (snapshot to item) to choices
        else { failure = true; message = "Connect the appropriate tracker in Accounts & sync, then reopen this update." }
    }
    fun confirmAccount(checked: TrackerReviewApproval) {
        if (busy || verifying) return
        busy = true
        scope.launch {
            try {
                val changed = store.confirmAccount(checked)
                failure = false
                message = if (changed) "Update approved for the named account. Delivery remains visible in the pending sections."
                    else "This update changed. The list has been refreshed."
                selectedKey = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                failure = true; message = "Account confirmation could not finish. Refresh and review the linked account again."
                DiagnosticsLog.throwable("Tracker recipient approval did not finish", error)
            } finally { approval = null; busy = false; refresh++ }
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
        fun closeDetail() { if (!busy) { verificationJob?.cancel(); accountChoices = null; approval = null; selectedKey = null } }
        MidnightDialogHost(onDismiss = ::closeDetail, canDismiss = !busy,
            header = { close -> MidnightMediaHeader("Tracker update", selected.title, selected.caption(), if (close && !busy) ::closeDetail else null) },
            footer = { MidnightDialogFooter(quietText = "Back", onQuiet = ::closeDetail, enabled = !busy) }) {
            MidnightInlineNotice(selected.status(store))
            if (!retry) MidnightInlineNotice("Review the linked account or sync settings before sending this update.")
            if (verifying) MidnightInlineNotice("Checking the linked account…")
            if (failure) message?.let { MidnightInlineNotice(it, tone = MidnightNoticeTone.ERROR) }
            MidnightFilledAction("Retry update", { act(snapshot, selected, false) }, enabled = retry && !busy && !verifying,
                modifier = if (retry) Modifier.midnightInitialFocus() else Modifier)
            val reviewable = store.accountReviewServices(selected).isNotEmpty()
            if (reviewable) MidnightFilledAction("Review linked account", { beginAccountReview(snapshot, selected) }, enabled = !busy && !verifying,
                modifier = if (!retry) Modifier.midnightInitialFocus() else Modifier)
            MidnightQuietAction("Discard update", { discard = snapshot to selected }, destructive = true, enabled = !busy && !verifying,
                modifier = if (!retry && !reviewable) Modifier.midnightInitialFocus() else Modifier)
        }
    }
    accountChoices?.let { (request, choices) -> MidnightDialogHost(onDismiss = { accountChoices = null },
        header = { close -> MidnightMediaHeader("Tracker update", "Choose the receiving tracker", request.second.title,
            if (close) ({ accountChoices = null }) else null) }) {
        choices.forEachIndexed { index, service -> MidnightChoiceRow(service.label, index == 0, onSelect = {
            accountChoices = null; verify(request.first, request.second, service)
        }) }
    } }
    approval?.let { checked ->
        val service = checked.destination.target.service.label
        val identity = when (checked.originalAccountMatches) {
            true -> "The original tracker account is verified."
            false -> "This update was queued for a different tracker account."
            null -> "The original tracker account could not be verified. Confirm that this update belongs to you."
        }
        val removes = when (val item = checked.item) {
            is TrackerReviewItem.Choice -> item.intent.operation == "remove"
            is TrackerReviewItem.Older -> item.review.receipt.payload["op"]?.jsonPrimitive?.contentOrNull == "remove"
            else -> false
        }
        MidnightConfirmDialog("Tracker account review", if (removes) "Remove from this account?" else "Send to this account?",
            "${checked.item.title} · ${checked.item.caption()}.\n$service: ${checked.destination.displayName}\n" +
                "Anilife profile: ${Profiles.active?.name ?: "Guest"}.\n$identity" +
                (if (removes) " This removes the tracker entry, including its recorded history. Local positions stay on this device." else ""),
            if (removes) "Remove from $service" else "Approve update", onConfirm = { confirmAccount(checked) },
            onDismiss = { if (!busy) approval = null }, destructive = removes, confirmEnabled = !busy, dismissEnabled = !busy)
    }
    discard?.let { (snapshot, item) -> MidnightConfirmDialog("Tracker update", "Discard this update?",
        "${item.title} · ${item.caption()}. Further retries will stop and local progress will be kept.", "Discard update",
        onConfirm = { discard = null; act(snapshot, item, true) }, onDismiss = { discard = null }, confirmEnabled = !busy, dismissEnabled = !busy) }
}
