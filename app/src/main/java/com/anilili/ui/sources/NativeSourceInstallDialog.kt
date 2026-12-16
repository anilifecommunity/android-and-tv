package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.NativeSourceInstallState
import com.anilili.data.model.MediaKind
import com.anilili.ui.adaptive.LocalAppDeviceProfile
import com.anilili.ui.adaptive.TvNativeTextField
import com.anilili.ui.dialogs.*

/** Shares Anilife's phone/TV modal, D-pad fields and actions; no predecessor UI conventions. */
@Composable
internal fun NativeSourceInstallDialog(state: NativeSourceInstallState, vm: SourcesViewModel) {
    val review = state.review
    val discovery = state.discovery
    var choices by remember(state.ticket, discovery) { mutableStateOf(emptyMap<String, String>()) }
    MidnightModal(onDismiss = { vm.cancelNativeReview(state.ticket) }) {
        MidnightModalTitle("Sources", when {
            state.cancelling -> "Closing package review"
            review != null -> "Review native code"
            discovery != null -> "Review discovered sources"
            state.working -> "Preparing package"
            else -> "Package review"
        }, null)
        if (state.working) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.message?.let { MidnightInlineNotice(it) }
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (review != null) {
                item { Text(review.name, style = MaterialTheme.typography.titleMedium) }
                item { Text(if (state.reuseApproval) "This profile already approved these exact bytes. Rediscovery refreshes its configured sources using the saved settings."
                    else "Native packages run with Anilife’s permissions. Approve code only from publishers you trust. This approval applies to this profile and these exact bytes.") }
                item { Text("Repository: ${review.code.repositoryUrl}", style = MaterialTheme.typography.bodySmall) }
                item { Text("Version: ${review.code.nativeVersion?.takeIf { it >= 0 } ?: "unknown"} · ${review.code.artifact.bytes} bytes", style = MaterialTheme.typography.bodySmall) }
                item { Text("SHA-256: ${review.code.artifact.sha256}", style = MaterialTheme.typography.bodySmall) }
                item { Text("Reviewing these bytes does not run code. Discovery runs it before the final source choices are saved.", style = MaterialTheme.typography.bodySmall) }
            }
            if (discovery != null) {
                if (discovery.discovery.requiredChoices.isNotEmpty()) item {
                    Text("Configured copies need distinct stable IDs. Use the same IDs when updating to keep saved sources connected.")
                }
                items(discovery.discovery.sources, key = { it.selector.fingerprint }) { source ->
                    Text(source.name, style = MaterialTheme.typography.titleMedium)
                    Text("${source.humanLanguages.joinToString()} · ${source.contentKinds.joinToString { when (it) {
                        MediaKind.ANIME -> "Anime"; MediaKind.MOVIE -> "Movies"; MediaKind.TV -> "TV"; else -> it.name.lowercase()
                    } }}", style = MaterialTheme.typography.bodySmall)
                    val key = source.selector.fingerprint
                    if (key in discovery.discovery.requiredChoices) {
                        Text("Copy ${key.take(12)}", style = MaterialTheme.typography.bodySmall)
                        if (LocalAppDeviceProfile.current.isTv) TvNativeTextField(choices[key].orEmpty(),
                            { if (!state.working) choices = choices + (key to it.take(128)) }, hint = "Stable source ID",
                            modifier = Modifier.fillMaxWidth(), focusable = !state.working)
                        else OutlinedTextField(choices[key].orEmpty(), { choices = choices + (key to it.take(128)) },
                            label = { Text("Stable source ID") }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !state.working)
                    }
                }
            }
        }
        if (review != null) MidnightFilledAction(if (state.reuseApproval) "Discover approved code" else "Approve code and discover",
            { vm.discoverNativePackage(state.ticket) }, enabled = !state.working)
        if (discovery != null) MidnightFilledAction("Save sources", { vm.commitNativePackage(state.ticket, choices) },
            enabled = !state.working && discovery.discovery.requiredChoices.all { !choices[it].isNullOrBlank() })
        MidnightQuietAction(if (state.cancelling) "Closing…" else if (review == null && discovery == null && !state.working) "Done" else "Cancel",
            { vm.cancelNativeReview(state.ticket) }, enabled = !state.cancelling)
    }
}
