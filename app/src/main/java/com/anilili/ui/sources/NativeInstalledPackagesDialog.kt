package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.*
import com.anilili.data.profiles.Profiles
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private class NativeInstalledPage(val parents: List<NativeParentState>, val sources: List<NativeInstalledPackage>, val failed: Boolean)

@Composable
internal fun NativeInstalledPackagesDialog(revision: Long, busy: Set<String>, vm: SourcesViewModel, onDismiss: () -> Unit) {
    var offset by rememberSaveable { mutableIntStateOf(0) }
    var removing by remember { mutableStateOf<NativeParentState?>(null) }
    val profile by Profiles.activeId.collectAsState()
    val context = LocalContext.current
    val page by produceState<NativeInstalledPage?>(null, offset, revision, profile) {
        value = null
        value = try {
            val originalProfile = profile
            val parents = vm.nativePackageGroups(offset)
            val sources = vm.installedNativeSources()
            currentCoroutineContext().ensureActive()
            check(Profiles.activeId.value == originalProfile && sources.all { it.profileId == (originalProfile ?: "default") })
            NativeInstalledPage(parents, sources, false)
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { NativeInstalledPage(emptyList(), emptyList(), true) }
    }
    MidnightModal(onDismiss = onDismiss) {
        MidnightModalTitle("Sources", "Installed native packages", "Code packages are shared on this device. Each profile approves its own sources and settings.")
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (page == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (page?.failed == true) item { MidnightInlineNotice("Installed packages could not be read. Saved titles and progress are preserved.", tone = MidnightNoticeTone.ERROR) }
            if (page?.parents?.isEmpty() == true && page?.failed == false) item { Text("No installed packages on this page.") }
            page?.parents.orEmpty().forEach { parent ->
                val sources = page?.sources.orEmpty().filter { it.source.packageKey == parent.packageKey }
                item(key = "package:${parent.packageKey}") {
                    Text(parent.nativeId, style = MaterialTheme.typography.titleMedium)
                    Text("Version ${parent.currentCode?.nativeVersion?.takeIf { it >= 0 } ?: "unknown"}", style = MaterialTheme.typography.bodySmall)
                    Text(parent.repositoryUrl, style = MaterialTheme.typography.bodySmall)
                    Text(if (sources.isEmpty()) "Approval needed for this profile" else "${sources.size} sources approved for this profile", style = MaterialTheme.typography.bodySmall)
                    MidnightQuietAction(if (sources.isEmpty()) "Review for this profile" else "Refresh configured sources",
                        { vm.reviewInstalledNative(parent) }, enabled = parent.packageKey !in busy)
                }
                items(sources.filter { "settings" in it.source.capabilities }, key = { "settings:${it.source.ownerKey}" }) { installed ->
                    MidnightQuietAction("Settings: ${installed.source.name}", { vm.openNativeSettings(installed, context::startActivity) },
                        enabled = parent.packageKey !in busy)
                }
                item(key = "actions:${parent.packageKey}") {
                    if (parent.previousSha256 != null) MidnightQuietAction("Review previous version", { vm.reviewInstalledNative(parent, rollback = true) }, enabled = parent.packageKey !in busy)
                    MidnightQuietAction("Remove package", { removing = parent }, enabled = parent.packageKey !in busy)
                    HorizontalDivider()
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MidnightQuietAction("Previous", { offset = (offset - 40).coerceAtLeast(0) }, enabled = offset > 0 && page != null)
            MidnightQuietAction("Next", { offset += 40 }, enabled = page?.parents?.size == 40 && offset < 240)
        }
        MidnightFilledAction("Done", onDismiss)
    }
    removing?.let { parent -> MidnightConfirmDialog(onDismiss = { removing = null }, kicker = "Native package",
        title = "Remove ${parent.nativeId}?", body = "Removes this code package and its sources for every profile on this device. Saved titles, downloads, lists and progress remain.",
        confirmText = "Remove", onConfirm = { removing = null; vm.removeNativePackage(parent) }) }
}
