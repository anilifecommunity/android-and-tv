package com.anilili.ui.sources

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anilili.BuildConfig
import com.anilili.data.extensions.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.settings.SettingsStore
import com.anilili.ui.components.PageSearch
import com.anilili.ui.dialogs.*
import com.anilili.ui.adaptive.focusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

@Composable
internal fun SourcesScreen(onVideo: () -> Unit, vm: SourcesViewModel = viewModel()) {
    val profile by Profiles.activeId.collectAsState()
    key(profile) { SourcesScreenContent(profile ?: "default", onVideo, vm) }
}

@Composable
private fun SourcesScreenContent(profile: String, onVideo: () -> Unit, vm: SourcesViewModel) {
    val rawState by vm.state.collectAsState()
    val state = rawState.takeIf { it.profileId == profile } ?: SourcesState()
    val busy by vm.busy.collectAsState()
    val installing by vm.installing.collectAsState()
    val nativeInstall by vm.nativeInstallState.collectAsState()
    val context = LocalContext.current
    val choices by SettingsStore.extensionSourceChoices.collectAsState()
    val disabledBuiltIns by SettingsStore.disabledProviders.collectAsState()
    val autoUpdates by SettingsStore.extensionAutoUpdates.collectAsState()
    val defaultSetup by SettingsStore.extensionDefaultSetup.collectAsState()
    var categoryName by rememberSaveable { mutableStateOf(SourceCategory.STREAMING.name) }
    val category = SourceCategory.entries.firstOrNull { it.name == categoryName } ?: SourceCategory.STREAMING
    var query by rememberSaveable { mutableStateOf("") }
    var installedOnly by rememberSaveable { mutableStateOf(false) }
    var language by rememberSaveable { mutableStateOf("") }
    var filters by rememberSaveable { mutableStateOf(false) }
    var repositories by rememberSaveable { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var addingNative by rememberSaveable { mutableStateOf(false) }
    var addingComicsRepository by rememberSaveable { mutableStateOf(false) }
    var comicsPackages by rememberSaveable { mutableStateOf<String?>(null) }
    var removingComicsRepository by remember { mutableStateOf<NativeMihonRepositoryState?>(null) }
    var nativePackages by rememberSaveable { mutableStateOf<String?>(null) }
    var installedNative by rememberSaveable { mutableStateOf(false) }
    var removingNative by remember { mutableStateOf<NativeRepositoryState?>(null) }
    var removingNativePackage by remember { mutableStateOf<NativeParentState?>(null) }
    var install by remember { mutableStateOf<SourceOffer?>(null) }
    var removing by remember { mutableStateOf<InstalledExtensionSource?>(null) }
    var removingCompiled by remember { mutableStateOf<SourceInventoryItem?>(null) }
    var configuring by remember { mutableStateOf<InstalledExtensionSource?>(null) }
    var configuringCompiled by remember { mutableStateOf<CompiledSourceInventory?>(null) }
    var website by remember { mutableStateOf<CompiledSourceInventory?>(null) }
    var browsingOwner by rememberSaveable { mutableStateOf<String?>(null) }
    val browsing = state.items.firstNotNullOfOrNull { it.installation?.takeIf { source -> source.ownerKey == browsingOwner } }
    var removingRepository by remember { mutableStateOf<ExtensionRepositoryRecord?>(null) }
    var renamingRepository by remember { mutableStateOf<ExtensionRepositoryRecord?>(null) }
    var approvingRepository by remember { mutableStateOf<ExtensionRepositoryRecord?>(null) }
    var comparing by remember { mutableStateOf<SourceInventoryItem?>(null) }
    var nativeOrigins by rememberSaveable { mutableStateOf<String?>(null) }
    var equivalent by remember { mutableStateOf<Pair<SourceInventoryItem, SourceInventoryItem>?>(null) }
    val duplicates by produceState<Map<String, List<SourceInventoryItem>>>(emptyMap(), state.items) {
        value = withContext(Dispatchers.Default) { possibleSourceDuplicates(state.items) }
    }
    val visible by produceState<List<SourceInventoryItem>>(emptyList(), state.items, category, query, installedOnly, language) {
        value = withContext(Dispatchers.Default) { state.items.filter { it.matches(category, query, installedOnly, language) } }
    }
    DisposableEffect(vm) { onDispose { vm.stopTests(); vm.leaveNative() } }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 100.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Sources", style = MaterialTheme.typography.headlineLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MidnightQuietAction("Filters", { filters = true })
                MidnightQuietAction("Repositories", { repositories = true })
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SourceCategory.entries.forEach { option ->
                    FilterChip(selected = category == option, onClick = { categoryName = option.name }, label = { Text(option.label) },
                        modifier = Modifier.focusHighlight(shape = MaterialTheme.shapes.small))
                }
            }
        }
        item { PageSearch(query, { query = it.take(128) }, "Search sources", "Clear source search", resultSummary = "${visible.size} sources") }
        state.message?.let { message -> item {
            MidnightInlineNotice(message)
            MidnightQuietAction("Dismiss", vm::clearMessage)
        } }
        if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (!state.loading && visible.isEmpty()) item {
            Text("No sources match these filters.")
            MidnightQuietAction("Reset filters", { query = ""; installedOnly = false; language = "" })
            MidnightQuietAction("Add repository", { adding = true })
        }
        items(visible, key = { it.key }) { item ->
            Surface(shape = MaterialTheme.shapes.large, tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var expandedOffers by rememberSaveable { mutableStateOf(false) }
                    val enabled = if (item.builtIn != null) item.builtIn !in disabledBuiltIns else choices?.disabled?.contains(item.key) == false
                    val installed = item.installation
                    val native = item.native
                    val compiled = item.compiled
                    MidnightSettingSwitchRow(item.name, checked = enabled && (item.builtIn != null || installed != null),
                        onCheckedChange = { vm.enabled(item, it) }, enabled = choices != null && item.key !in busy && (item.builtIn != null || installed != null),
                        description = when {
                            item.builtIn != null -> "Built-in source"
                            native != null && item.nativeAlternatives.isNotEmpty() -> "Chosen origin · ${native.source.version} · ${item.nativeAlternatives.size + 1} grouped offers"
                            native != null -> "Installed native ${native.source.version}"
                            compiled?.source?.metadata?.broken == true -> "Marked unavailable by its source catalogue"
                            compiled != null -> if (installed != null) "Bundled Comics source · ${compiled.source.version}" else "Removed bundled source"
                            installed != null && item.offers.isEmpty() -> "Installed ${installed.version} · repository metadata unavailable"
                            installed != null -> "Installed ${installed.version}"
                            else -> "Available to install"
                        })
                    if (item.builtIn != null || installed != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            MidnightQuietAction("Prefer", { vm.prefer(item) }, enabled = enabled && item.key !in busy)
                            if (installed != null) MidnightQuietAction("Remove", {
                                if (native != null) removingNativePackage = native.parent
                                else if (compiled != null) removingCompiled = item else removing = installed
                            }, enabled = item.key !in busy)
                        }
                    }
                    if (compiled != null && installed == null && !compiled.source.metadata.broken)
                        MidnightQuietAction("Restore source", { vm.setCompiledInstalled(item, true) }, enabled = item.key !in busy)
                    if (installed != null) {
                        MidnightQuietAction("Browse", { browsingOwner = installed.ownerKey }, enabled = enabled && item.key !in busy)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            MidnightQuietAction("Check runtime", { vm.checkRuntime(item) }, enabled = enabled && item.key !in busy)
                            if (native != null) {
                                if ("settings" in native.source.capabilities) MidnightQuietAction("Settings", { vm.openNativeSettings(native, context::startActivity) }, enabled = item.key !in busy)
                            } else if (compiled != null) MidnightQuietAction("Settings", { configuringCompiled = compiled }, enabled = item.key !in busy)
                            else MidnightQuietAction("Settings", { configuring = installed }, enabled = enabled && item.key !in busy)
                            if (installed.previousEntrySha256 != null) MidnightQuietAction("Roll back", { vm.rollback(installed) }, enabled = item.key !in busy)
                        }
                        if (compiled != null) MidnightQuietAction("Source website", { website = compiled }, enabled = enabled && item.key !in busy)
                    }
                    if (item.key in installing) MidnightQuietAction("Cancel installation", { vm.cancelInstall(item.key) })
                    if (!duplicates[item.key].isNullOrEmpty()) MidnightQuietAction("Compare possible duplicate offers", { comparing = item }, enabled = item.key !in busy)
                    if (item.nativeAlternatives.isNotEmpty()) MidnightQuietAction("Source origins (${item.nativeAlternatives.size + 1})", { nativeOrigins = item.key })
                    if (item.offers.groupBy { it.source.versionCode }.values.any { group -> group.map { it.source.code.sha256 }.distinct().size > 1 }
                        || item.offers.groupBy { it.source.version }.values.any { group -> group.map { it.source.code.sha256 }.distinct().size > 1 }) {
                        MidnightInlineNotice("Conflicting package bytes are advertised. Your selected repository remains unchanged.", tone = MidnightNoticeTone.WARNING)
                    }
                    if (item.offers.size > 1) MidnightQuietAction(if (expandedOffers) "Hide alternate offers" else "Repository offers (${item.offers.size})", { expandedOffers = !expandedOffers })
                    val shownOffers = if (expandedOffers) item.offers else listOfNotNull(item.offers.firstOrNull {
                        installed != null && installed.baseUrl == it.repository.trust.baseUrl && installed.identity == it.source.identity
                    } ?: item.offers.firstOrNull())
                    shownOffers.forEach { offer ->
                        val compatibility = offer.source.compatibility(BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
                        val selectedOrigin = installed == null || installed.baseUrl == offer.repository.trust.baseUrl && installed.identity == offer.source.identity
                        Text("${offer.repository.displayName} · ${offer.source.version} · ${offer.source.humanLanguages.joinToString()}", style = MaterialTheme.typography.bodyMedium)
                        Text(when {
                            compatibility != null -> "Incompatible: ${compatibility.wireName}"
                            offer.stale -> "Cached inventory expired. Refresh the repository before installing."
                            !selectedOrigin -> "Alternate repository. Remove the current package before selecting another origin; saved media and source choices stay."
                            installed?.entrySha256 == offer.source.entrySha256 -> "Current verified package"
                            else -> "Verified repository offer"
                        }, style = MaterialTheme.typography.bodySmall)
                        Text(offer.repository.trust.baseUrl, style = MaterialTheme.typography.bodySmall)
                        Text("${offer.source.licenceId} · signing key ${offer.signingKeyId}", style = MaterialTheme.typography.bodySmall)
                        val key = extensionSourceOfferKey(offer.repository.trust.baseUrl, offer.source.identity)
                        if (installed?.entrySha256 != offer.source.entrySha256) MidnightQuietAction(if (installed == null) "Install" else "Update",
                            { install = offer }, enabled = compatibility == null && !offer.stale && selectedOrigin && item.key !in busy && key !in busy)
                    }
                }
            }
        }
    }

    if (filters) MidnightModal(onDismiss = { filters = false }) {
        MidnightModalTitle("Sources", "Filters", null)
        MidnightSettingSwitchRow("Installed only", installedOnly, { installedOnly = it })
        val languages = remember(state.items) { state.items.flatMap { it.languages }.distinct().sorted() }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            MidnightQuietAction(if (language.isEmpty()) "All languages (selected)" else "All languages", { language = "" })
            languages.forEach { code -> MidnightQuietAction(if (language == code) "$code (selected)" else code, { language = code }) }
        }
        MidnightFilledAction("Done", { filters = false })
    }
    if (repositories) MidnightModal(onDismiss = { repositories = false }) {
        MidnightModalTitle("Sources", "Repositories", "Removing a repository retains installed sources, saved media and publisher history.")
        MidnightSettingSwitchRow("Set up trusted sources automatically", defaultSetup, {
            SettingsStore.setExtensionDefaultSetup(it)
            if (it) SourceDefaultSetupScheduler.schedule(context)
        }, description = "Sets up compatible official sources and reviewed release packages on Wi-Fi. Sources open lazily; disabled or removed sources keep your choices. Comics and Movies & TV keep their own settings.")
        if (defaultSetup) {
            val setupStatus by produceState(SourceDefaultSetupStatus.PENDING, context) {
                try { SourceDefaultSetupScheduler.status(context).collect { value = it } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { value = SourceDefaultSetupStatus.UNAVAILABLE }
            }
            Text(setupStatus.message, style = MaterialTheme.typography.bodySmall)
            if (setupStatus in setOf(SourceDefaultSetupStatus.NOT_STARTED, SourceDefaultSetupStatus.STOPPED, SourceDefaultSetupStatus.UNAVAILABLE)) {
                MidnightQuietAction("Queue trusted source setup", { SourceDefaultSetupScheduler.schedule(context) })
            }
        }
        MidnightSettingSwitchRow("Update installed sources automatically", autoUpdates, SettingsStore::setExtensionAutoUpdates,
            description = "Checks every 12 hours on an unmetered network. Keeps your selected publishers and disabled choices; yields to playback and source use.")
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            state.repositories.forEach { repository ->
                Text(repository.displayName, style = MaterialTheme.typography.titleMedium)
                Text(repository.trust.baseUrl, style = MaterialTheme.typography.bodySmall)
                Text(if (repository.lastSyncedAt == 0L) "No verified inventory yet" else "Cached signed inventory", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MidnightQuietAction("Refresh", { vm.refresh(repository) }, enabled = repository.trust.baseUrl !in busy)
                    MidnightQuietAction("Remove", { removingRepository = repository }, enabled = repository.trust.baseUrl !in busy)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MidnightQuietAction("Rename", { repositories = false; renamingRepository = repository }, enabled = repository.trust.baseUrl !in busy)
                    MidnightQuietAction("Signing keys", { repositories = false; approvingRepository = repository }, enabled = repository.trust.baseUrl !in busy)
                }
            }
            state.nativeRepositories.forEach { repository ->
                Text(repository.manifest.name, style = MaterialTheme.typography.titleMedium)
                Text(repository.manifest.url, style = MaterialTheme.typography.bodySmall)
                Text(if (repository.refreshFailed) "Unverified native repository. Last refresh failed; cached metadata retained."
                    else "Unverified native repository", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MidnightQuietAction("Refresh", { vm.refreshNativeRepository(repository) }, enabled = repository.manifest.url !in busy)
                    MidnightQuietAction("Remove", { removingNative = repository }, enabled = repository.manifest.url !in busy)
                }
                MidnightQuietAction("Package lists", { repositories = false; nativePackages = repository.manifest.url })
            }
            state.comicsRepositories.forEach { repository ->
                Text(repository.name ?: "Comics repository", style = MaterialTheme.typography.titleMedium)
                Text(repository.url, style = MaterialTheme.typography.bodySmall)
                Text(if (repository.refreshFailed) "Last refresh failed; cached Comics metadata retained." else "Comics package inventory", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MidnightQuietAction("Refresh", { vm.refreshComicsRepository(repository) }, enabled = repository.url !in busy)
                    MidnightQuietAction("Remove", { removingComicsRepository = repository }, enabled = repository.url !in busy)
                }
                MidnightQuietAction("Packages", { repositories = false; comicsPackages = repository.url })
            }
        }
        MidnightQuietAction("Add repository", { repositories = false; adding = true })
        MidnightQuietAction("Add native repository", { repositories = false; addingNative = true })
        MidnightQuietAction("Add Comics repository", { repositories = false; addingComicsRepository = true })
        MidnightQuietAction("Installed native packages", { repositories = false; installedNative = true })
        MidnightFilledAction("Done", { repositories = false })
    }
    if (adding) AddRepositoryDialog({ adding = false }, { trust -> adding = false; vm.add(trust) })
    if (addingNative) AddNativeRepositoryDialog(vm, { addingNative = false })
    if (addingComicsRepository) AddComicsRepositoryDialog(vm, { addingComicsRepository = false })
    comicsPackages?.let { address ->
        val repository = state.comicsRepositories.firstOrNull { it.url == address }
        if (repository != null) ComicsRepositoryPackagesDialog(repository, state.inventoryRevision, busy, vm, { comicsPackages = null })
        else LaunchedEffect(address, state.loading) { if (!state.loading) comicsPackages = null }
    }
    removingComicsRepository?.let { repository -> MidnightConfirmDialog(onDismiss = { removingComicsRepository = null }, kicker = "Comics repository",
        title = "Remove this repository?", body = "Installed sources, library entries, progress and source settings are preserved.",
        confirmText = "Remove", onConfirm = { removingComicsRepository = null; vm.removeComicsRepository(repository) }) }
    nativePackages?.let { address ->
        val repository = state.nativeRepositories.firstOrNull { it.manifest.url == address }
        if (repository != null) NativeRepositoryPackagesDialog(repository, state.inventoryRevision, busy, vm, { nativePackages = null })
        else LaunchedEffect(address, state.loading) { if (!state.loading) nativePackages = null }
    }
    removingNative?.let { repository -> MidnightConfirmDialog(onDismiss = { removingNative = null }, kicker = "Native repository",
        title = "Remove ${repository.manifest.name}?", body = "Cached package lists are removed. Saved media and progress remain.",
        confirmText = "Remove", onConfirm = { removingNative = null; vm.removeNativeRepository(repository) }) }
    configuring?.let { source -> key(source.ownerKey, source.lifecycle) { SourceSettingsDialog(source, { configuring = null }) } }
    configuringCompiled?.let { source -> key(source.profileId, source.source.ownerKey, source.choice.lifecycle) {
        CompiledSourceSettingsDialog(source, { configuringCompiled = null })
    } }
    website?.let { source -> key(source.profileId, source.source.ownerKey, source.choice.lifecycle) {
        CompiledSourceBrowserDialog(source, { website = null })
    } }
    browsing?.let { source -> key(source.ownerKey, source.lifecycle) {
        SourceBrowseDialog(source, { browsingOwner = null }, onVideoReady = onVideo)
    } }
    renamingRepository?.let { repository -> RepositoryRenameDialog(repository, { renamingRepository = null },
        { name -> renamingRepository = null; vm.rename(repository, name) }) }
    approvingRepository?.let { repository -> RepositoryTrustDialog(repository, { approvingRepository = null },
        { previous, approved -> approvingRepository = null; vm.approveTrust(previous, approved) }) }
    install?.let { offer -> MidnightConfirmDialog(
        onDismiss = { install = null }, kicker = "Source package", title = "Install ${offer.source.name}?",
        body = "${offer.source.version}\n${offer.repository.trust.baseUrl}\nPublisher approval and all package bytes will be checked again before installation. Source code runs only when requested.",
        confirmText = "Install", destructive = false, onConfirm = { install = null; vm.install(offer) },
        details = { Text("Approved signing keys", style = MaterialTheme.typography.labelMedium)
            offer.repository.trust.publicKeys.filterKeys { it !in offer.repository.trust.revokedKeyIds }
                .forEach { (id, value) -> Text("$id: $value", style = MaterialTheme.typography.bodySmall) }
            Text("Package SHA256: ${offer.source.code.sha256}", style = MaterialTheme.typography.bodySmall)
            Text("Provenance SHA256: ${offer.source.provenance.sha256}", style = MaterialTheme.typography.bodySmall) }) }
    removing?.let { source -> MidnightConfirmDialog(onDismiss = { removing = null }, kicker = "Source package", title = "Remove this source?",
        body = "The installed package is removed. Library entries, reading/watch progress, downloads and source choices are preserved.",
        confirmText = "Remove", onConfirm = { removing = null; vm.uninstall(source) }) }
    removingCompiled?.let { item -> MidnightConfirmDialog(onDismiss = { removingCompiled = null }, kicker = "Bundled source", title = "Remove this source?",
        body = "The source is removed from this profile. Saved titles, reading progress, downloads and source settings are preserved. You can restore it in Sources.",
        confirmText = "Remove", onConfirm = { removingCompiled = null; vm.setCompiledInstalled(item, false) }) }
    removingRepository?.let { repository -> MidnightConfirmDialog(onDismiss = { removingRepository = null }, kicker = "Repository", title = "Remove ${repository.displayName}?",
        body = "Installed packages and saved media remain. Trust and rollback history are retained if you add this repository again.",
        confirmText = "Remove", onConfirm = { removingRepository = null; vm.remove(repository) }) }
    comparing?.let { primary -> MidnightModal(onDismiss = { comparing = null }) {
        MidnightModalTitle("Source offers", "Compare possible duplicates", "Equal code bytes are only a suggestion. Independent publishers remain separate until you explicitly approve equivalence.")
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            duplicates[primary.key].orEmpty().forEach { alternate ->
                MidnightQuietAction("${alternate.name} · ${alternate.native?.parent?.repositoryUrl ?: alternate.offers.firstOrNull()?.repository?.displayName.orEmpty()}", {
                    comparing = null; equivalent = primary to alternate
                })
            }
        }
        MidnightQuietAction("Cancel", { comparing = null })
    } }
    equivalent?.let { (primary, alternate) ->
        if (primary.native != null && alternate.native != null) {
            NativeSourceAliasReview(primary, alternate, { equivalent = null }, { equivalent = null; vm.approveNativeAlias(primary.native, alternate.native) })
        } else {
        var confirmed by remember(primary.key, alternate.key) { mutableStateOf(false) }
        var retire by remember(primary.key, alternate.key) { mutableStateOf(false) }
        MidnightConfirmDialog(onDismiss = { equivalent = null }, kicker = "Source equivalence", title = "Keep ${primary.name} as the source owner?",
            body = "Repository offers will be grouped. The selected update origin and independent signing approvals stay. Credentials, media identities and saved progress are never merged or transferred.",
            confirmText = "Approve equivalence", destructive = false,
            confirmEnabled = confirmed && (alternate.installation == null || primary.installation != null && retire),
            onConfirm = { equivalent = null; vm.approveAlias(primary, alternate) }, details = {
                Text("Keep", style = MaterialTheme.typography.labelMedium)
                primary.offers.forEach { Text("${it.repository.trust.baseUrl}\nKey ${it.signingKeyId}\nProvenance ${it.source.provenance.sha256}", style = MaterialTheme.typography.bodySmall) }
                Text("Alternate", style = MaterialTheme.typography.labelMedium)
                alternate.offers.forEach { Text("${it.repository.trust.baseUrl}\nKey ${it.signingKeyId}\nProvenance ${it.source.provenance.sha256}", style = MaterialTheme.typography.bodySmall) }
                MidnightSettingSwitchRow("I confirm these are equivalent sources", confirmed, { confirmed = it })
                if (alternate.installation != null) {
                    MidnightSettingSwitchRow("Retire the alternate installed package", retire, { retire = it }, enabled = primary.installation != null,
                        description = if (primary.installation == null) "Choose the already installed source as the owner to keep." else "Saved media and source choices remain.")
                }
            })
        }
    }
    nativeOrigins?.let { key ->
        val grouped = state.items.firstOrNull { it.key == key && it.nativeAlternatives.isNotEmpty() }
        if (grouped != null) NativeSourceOrigins(grouped, busy, vm) { nativeOrigins = null }
        else LaunchedEffect(key, state.items) { nativeOrigins = null }
    }
    removingNativePackage?.let { parent -> MidnightConfirmDialog(onDismiss = { removingNativePackage = null }, kicker = "Native package",
        title = "Remove ${parent.nativeId}?", body = "Removes this package and all its sources for every profile. Saved titles, downloads, lists and progress remain.",
        confirmText = "Remove", onConfirm = { removingNativePackage = null; vm.removeNativePackage(parent) }) }
    if (installedNative) NativeInstalledPackagesDialog(state.inventoryRevision, busy, vm, { installedNative = false })
    if (nativeInstall.working || nativeInstall.review != null || nativeInstall.discovery != null || nativeInstall.message != null) {
        NativeSourceInstallDialog(nativeInstall, vm)
    }
}
@Composable
private fun AddRepositoryDialog(onDismiss: () -> Unit, onAdd: (ExtensionRepositoryTrust) -> Unit) {
    var url by rememberSaveable { mutableStateOf("") }
    var publisher by rememberSaveable { mutableStateOf("") }
    var keyId by rememberSaveable { mutableStateOf("") }
    var key by rememberSaveable { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    MidnightModal(onDismiss = onDismiss) {
        MidnightModalTitle("Sources", "Add signed repository", "Approve a publisher before installing its source packages. Adding a repository does not execute its sources.")
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MidnightQuietAction("Use official Anilife repository", { onAdd(ExtensionRepositoryTrust.Official) })
            SourceManagementField("Repository URL", url, { url = it.take(512) })
            SourceManagementField("Repository ID", publisher, { publisher = it.take(64) })
            SourceManagementField("Signing key ID", keyId, { keyId = it.take(64) })
            SourceManagementField("Public signing key (64 hex characters)", key, { key = it.take(64) })
            if (invalid) MidnightInlineNotice("Check the HTTPS repository URL, publisher ID and public signing key.", tone = MidnightNoticeTone.ERROR)
        }
        MidnightFilledAction("Approve and add", {
            val trust = runCatching { ExtensionRepositoryTrust(publisher.trim(), normalizeExtensionRepositoryUrl(url), mapOf(keyId.trim() to key.trim().lowercase())) }.getOrNull()
            if (trust == null || trust.publicKeys.values.any { !EXTENSION_HASH.matches(it) }) invalid = true else onAdd(trust)
        })
        MidnightQuietAction("Cancel", onDismiss)
    }
}
