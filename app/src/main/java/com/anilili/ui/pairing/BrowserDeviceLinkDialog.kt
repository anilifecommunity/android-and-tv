package com.anilili.ui.pairing

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.anilili.BuildConfig
import com.anilili.data.library.LibraryStore
import com.anilili.data.pairing.*
import com.anilili.data.profiles.Profiles
import com.anilili.ui.dialogs.*
import com.anilili.ui.profiles.QrCodeImage
import com.anilili.ui.theme.Midnight
import kotlinx.coroutines.delay

/** Production stays unavailable until a released device grant can be bound to existing auth. */
@Composable
internal fun BrowserDeviceLinkDialog(onDismiss: () -> Unit, onUsePhonePairing: () -> Unit) {
    val scope = rememberCoroutineScope()
    var demo by remember { mutableStateOf(false) }
    var scenario by remember { mutableStateOf(BrowserLinkFixtureCase.APPROVE) }
    val transport = remember(demo, scenario) {
        if (demo && BuildConfig.DEBUG) BrowserLinkFixture(scenario, SystemClock::elapsedRealtime) else UnavailableBrowserLink
    }
    val controller = remember(transport) {
        BrowserDeviceLink(scope, transport,
            capture = {
                val ticket = requireNotNull(LibraryStore.captureWriteTicket())
                LibraryStore.requireOriginalAccount(ticket)
                BrowserLinkOwner(Profiles.active?.name ?: "Guest", ticket)
            },
            requireOwner = { owner -> Profiles.withActiveProfile(owner.ticket.profile) { LibraryStore.requireOriginalAccount(owner.ticket) } },
            commitFixture = { owner, _ ->
                check(BuildConfig.DEBUG)
                // A demo confirms the existing owner only; it never writes fake credentials/bindings.
                Profiles.withActiveProfile(owner.ticket.profile) { LibraryStore.requireOriginalAccount(owner.ticket) }
            }, now = SystemClock::elapsedRealtime)
    }
    val state by controller.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) controller.cancel() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); controller.cancel() }
    }
    LaunchedEffect(controller) { controller.start() }
    val code = when (val current = state) {
        is BrowserLinkState.Pending -> current.code
        is BrowserLinkState.Offline -> current.code
        else -> null
    }
    val busy = state == BrowserLinkState.Committing
    fun close() { controller.cancel(); onDismiss() }
    MidnightDialogHost(onDismiss = ::close, canDismiss = !busy,
        header = { showClose -> MidnightMediaHeader("Accounts & sync", "Link Anilife account",
            "TV profile: ${Profiles.active?.name ?: "Guest"}", if (showClose && !busy) ::close else null) },
        footer = { MidnightDialogFooter(quietText = "Close", onQuiet = ::close, enabled = !busy) }) {
        if (demo) MidnightInlineNotice("Device-link demo. It uses synthetic responses and does not sign you in or change your local data.")
        when (val current = state) {
            BrowserLinkState.Unsupported -> {
                MidnightInlineNotice("Browser account linking is not available in this build. Your local library works without linking.")
                MidnightFilledAction("Use phone app pairing", { controller.cancel(); onUsePhonePairing() }, modifier = Modifier.midnightInitialFocus())
            }
            BrowserLinkState.Idle, BrowserLinkState.Requesting -> MidnightInlineNotice("Preparing a new code…")
            is BrowserLinkState.Pending -> MidnightInlineNotice("Demo code for ${current.profileName}. Waiting for the synthetic phone approval…")
            is BrowserLinkState.Offline -> {
                MidnightInlineNotice("The connection is offline. The code keeps its original expiry.")
                MidnightFilledAction("Retry", { controller.retry() }, modifier = Modifier.midnightInitialFocus())
            }
            BrowserLinkState.Expired -> MidnightInlineNotice("This code expired. Start again for a new code.")
            BrowserLinkState.Cancelled -> MidnightInlineNotice("Linking was cancelled. An earlier response cannot sign you in.")
            BrowserLinkState.Denied -> MidnightInlineNotice("The approval was declined.")
            BrowserLinkState.Revoked -> MidnightInlineNotice("This demo device was revoked. Re-linking is required; no local data was deleted.")
            BrowserLinkState.ChangedOwner -> MidnightInlineNotice("The TV profile or account changed. Start again from the intended profile.")
            BrowserLinkState.Failed -> MidnightInlineNotice("Linking could not continue. Start again for a new code.")
            is BrowserLinkState.Review -> {
                Text("${current.approval.accountName} · ${current.approval.remoteProfileName}", color = Midnight.Text)
                MidnightInlineNotice("Confirm the displayed demo account for ${current.profileName}. Existing guest data will be kept.")
                MidnightFilledAction("Confirm demo account", { controller.confirmFixture() }, modifier = Modifier.midnightInitialFocus())
            }
            BrowserLinkState.Committing -> MidnightInlineNotice("Checking this TV profile…")
            is BrowserLinkState.FixtureLinked -> {
                Text("Demo finished", color = Midnight.Text, style = MaterialTheme.typography.titleLarge)
                MidnightInlineNotice("${current.accountName} / ${current.remoteProfileName}, confirmed for ${current.localProfileName}. No real account was linked.")
            }
        }
        if (code != null) {
            Box(Modifier.size(220.dp).background(Color.White).padding(12.dp).semantics {
                contentDescription = "Demo verification QR. Readable code ${code.userCode}."
            }) { QrCodeImage(code.verificationUri, Modifier.size(196.dp)) }
            Text(code.userCode, color = Midnight.Text, style = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace))
            Text(code.verificationUri, color = Midnight.Text2)
            BrowserLinkExpiry(code.expiresAtMs, controller::expireIfNeeded)
            MidnightInlineNotice("This demo URL has no browser approval page yet. The response comes from the selected test scenario.")
            MidnightQuietAction("Cancel demo", { controller.cancel() }, modifier = if (state is BrowserLinkState.Pending) Modifier.midnightInitialFocus() else Modifier)
        }
        if (demo && state !is BrowserLinkState.Pending && state !is BrowserLinkState.Review && !busy && state !is BrowserLinkState.Offline && state != BrowserLinkState.Requesting) {
            MidnightFilledAction("New demo code", { controller.start() }, modifier = Modifier.midnightInitialFocus())
        }
        if (BuildConfig.DEBUG && !busy) {
            if (!demo) MidnightQuietAction("Test device-link flow", { demo = true })
            else BrowserLinkFixtureCase.entries.forEach { choice ->
                MidnightQuietAction("Test: ${choice.label}", {
                    if (choice == scenario) controller.start() else { controller.cancel(); scenario = choice }
                })
            }
        }
    }
}

@Composable
private fun BrowserLinkExpiry(expiresAtMs: Long, onExpired: () -> Unit) {
    var remaining by remember(expiresAtMs) { mutableLongStateOf((expiresAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(0)) }
    LaunchedEffect(expiresAtMs) {
        while (remaining > 0) {
            delay(minOf(remaining, 1_000))
            remaining = (expiresAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        }
        onExpired()
    }
    val seconds = (remaining + 999) / 1000
    Text("Expires in ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}", color = Midnight.Text2)
}
