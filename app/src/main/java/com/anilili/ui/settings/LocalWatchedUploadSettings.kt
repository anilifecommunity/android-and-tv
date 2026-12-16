package com.anilili.ui.settings

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.anilili.data.library.LibraryStore
import com.anilili.data.library.LocalWatchedUploadReview
import com.anilili.data.profiles.Profiles
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.ui.dialogs.*
import com.anilili.ui.theme.Midnight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LocalWatchedUploadSettingRow() {
    var visible by remember { mutableStateOf(false) }
    MidnightSettingRow("Upload local watched marks", description = "Review the account and titles before uploading existing local marks",
        onClick = { visible = true })
    if (visible) LocalWatchedUploadDialog { visible = false }
}

@Composable
private fun LocalWatchedUploadDialog(onDismiss: () -> Unit) {
    var review by remember { mutableStateOf<LocalWatchedUploadReview?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf<LocalWatchedUploadReview?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(refresh) {
        loading = true
        try { review = LibraryStore.reviewLocalWatchedUpload() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            review = null; message = "The linked account could not be checked. Connect it, then refresh. No upload was approved."
            DiagnosticsLog.throwable("Local watched recipient review did not finish", error)
        } finally { loading = false }
    }
    MidnightDialogHost(onDismiss = onDismiss, canDismiss = !busy,
        header = { close -> MidnightMediaHeader("Accounts & sync", "Upload local watched marks", "Profile: ${Profiles.active?.name ?: "Guest"}",
            if (close && !busy) onDismiss else null) },
        footer = { MidnightDialogFooter(quietText = "Close", onQuiet = onDismiss, extraQuietText = "Refresh", onExtraQuiet = { refresh++ }, enabled = !busy) }) {
        val current = review
        if (loading) MidnightInlineNotice("Checking the linked account…")
        else if (current == null) MidnightInlineNotice("No eligible local watched marks are available for this account.")
        else {
            Text("${current.destination.target.service.name}: ${current.destination.displayName}", color = Midnight.Text)
            MidnightInlineNotice("This batch contains ${current.entries.size} local title marks. Playback positions and downloads stay local. Nothing is uploaded until you confirm.")
            current.entries.forEach { Text(it.title, color = Midnight.Text2) }
            if (current.remaining > 0) MidnightInlineNotice("${current.remaining} more titles remain after this batch.")
            MidnightFilledAction("Review upload", { confirm = current }, enabled = !busy, modifier = Modifier.midnightInitialFocus())
        }
        message?.let { MidnightInlineNotice(it) }
    }
    confirm?.let { selected ->
        MidnightConfirmDialog("Upload local watched marks", "Approve this batch?",
            "Upload the ${selected.entries.size} displayed title marks to ${selected.destination.target.service.name}: ${selected.destination.displayName}? " +
                "This can mark those titles completed on that account. Existing playback positions are kept. Other provider connections receive no update from this choice.",
            "Approve upload", onConfirm = {
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            Profiles.withActiveProfile(selected.ticket.profile) { LibraryStore.approveLocalWatchedUpload(selected) }
                            message = "Approved for delivery. Marks remain local until the service confirms. Refresh to review pending titles."
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) {
                            message = "The batch or linked account changed. Refresh and review again."
                            DiagnosticsLog.throwable("Local watched upload approval did not finish", error)
                        } finally { busy = false; confirm = null; refresh++ }
                    }
                }
            }, onDismiss = { if (!busy) confirm = null }, confirmEnabled = !busy, dismissEnabled = !busy)
    }
}
