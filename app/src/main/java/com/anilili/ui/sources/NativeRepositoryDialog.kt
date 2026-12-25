package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.*
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AddNativeRepositoryDialog(vm: SourcesViewModel, onDismiss: () -> Unit) {
    var address by rememberSaveable { mutableStateOf("") }
    var proposal by remember { mutableStateOf<NativeRepositoryProposal?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val state by vm.state.collectAsState()
    fun selectAddress(value: String) {
        address = value.take(512)
        proposal = null
        failed = false
    }
    MidnightModal(onDismiss = onDismiss) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            MidnightModalTitle("Sources", "Add native repository", "Choose a CloudStream address or enter your own. These listings are unverified. Adding a repository does not install or approve code.")
            if (proposal == null) videoRepositoryDirectory.forEach { suggestion ->
                val added = state.nativeRepositories.any { it.manifest.url == suggestion.url }
                MidnightSettingRow(suggestion.name,
                    description = if (added) "Already added. Open Package lists to refresh available sources." else suggestion.description,
                    enabled = !added && !loading, showChevron = false,
                    onClick = { selectAddress(suggestion.url) })
            }
            SourceManagementField("Repository JSON URL", address, ::selectAddress)
            proposal?.let { review ->
                Text(review.manifest.name, style = MaterialTheme.typography.titleMedium)
                Text(review.manifest.url, style = MaterialTheme.typography.bodySmall)
                Text("${review.manifest.pluginLists.size} package lists", style = MaterialTheme.typography.bodyMedium)
            }
            if (failed) MidnightInlineNotice("Repository could not be reviewed. Check its public HTTPS JSON URL.", tone = MidnightNoticeTone.ERROR)
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        MidnightFilledAction(if (proposal == null) "Review repository" else "Add repository", {
            val reviewed = proposal
            if (reviewed != null) { vm.addNativeRepository(reviewed); onDismiss() }
            else {
                val requested = address
                loading = true; failed = false
                scope.launch {
                    try { val result = vm.reviewNativeRepository(requested); if (address == requested) proposal = result }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { if (address == requested) failed = true }
                    finally { loading = false }
                }
            }
        }, enabled = !loading && address.isNotBlank())
        MidnightQuietAction("Cancel", onDismiss)
    }
}

private class NativePackagePage(val items: List<CloudStreamPluginOffer>, val failed: Boolean)

@Composable
internal fun NativeRepositoryPackagesDialog(repository: NativeRepositoryState, revision: Long, busy: Set<String>,
    vm: SourcesViewModel, onDismiss: () -> Unit) {
    var offset by rememberSaveable(repository.manifest.url) { mutableIntStateOf(0) }
    val page by produceState<NativePackagePage?>(null, repository.manifest.url, offset, revision) {
        value = null
        value = try { NativePackagePage(vm.nativeOffers(repository.manifest.url, offset), false) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { NativePackagePage(emptyList(), true) }
    }
    MidnightModal(onDismiss = onDismiss) {
        MidnightModalTitle("Native repository", repository.manifest.name, "Unverified package inventory. Installation approval is separate.")
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (repository.manifest.url == REPLAY_MANIFEST) item {
                Text("The publisher lists Android 6 or newer. Some programmes require an account or a supported region.",
                    style = MaterialTheme.typography.bodySmall)
            }
            items(repository.manifest.pluginLists, key = { "list:$it" }) { address ->
                Text(address, style = MaterialTheme.typography.bodySmall)
                MidnightQuietAction(if (address in busy) "Refreshing list" else "Refresh package list",
                    { vm.refreshNativeList(repository, address) }, enabled = address !in busy && repository.manifest.url !in busy)
            }
            if (page == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (page?.failed == true) item { MidnightInlineNotice("Package cache could not be read. Refresh the package list to recover.", tone = MidnightNoticeTone.ERROR) }
            if (page?.items?.isEmpty() == true && page?.failed == false) item { Text("No cached packages on this page. Refresh a package list to load its inventory.") }
            items(page?.items.orEmpty(), key = { "offer:${it.offerKey}" }) { offer ->
                Text(offer.name, style = MaterialTheme.typography.titleMedium)
                Text("Version ${offer.declaredVersion?.takeIf { it >= 0 } ?: "unknown"} · ${offer.language ?: "language unspecified"}", style = MaterialTheme.typography.bodySmall)
                Text(offer.tvTypes.joinToString(), style = MaterialTheme.typography.bodySmall)
                Text(if (offer.explicitPackageIdentity) "Unverified native package" else "Unverified package with legacy name identity", style = MaterialTheme.typography.bodySmall)
                MidnightQuietAction("Review package", { vm.reviewNativePackage(repository, offer) }, enabled = offer.packageKey !in busy)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MidnightQuietAction("Previous", { offset = (offset - 50).coerceAtLeast(0) }, enabled = offset > 0 && page != null)
            MidnightQuietAction("Next", { offset += 50 }, enabled = page?.items?.size == 50 && offset < 20_000)
        }
        MidnightFilledAction("Done", onDismiss)
    }
}
