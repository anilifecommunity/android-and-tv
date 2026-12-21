package com.anilili.ui.sources

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anilili.BuildConfig
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.settings.SettingsStore
import com.anilili.data.profiles.Profiles
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class SourcesState(
    val profileId: String? = null,
    val items: List<SourceInventoryItem> = emptyList(),
    val repositories: List<ExtensionRepositoryRecord> = emptyList(),
    val nativeRepositories: List<NativeRepositoryState> = emptyList(),
    val inventoryRevision: Long = 0,
    val loading: Boolean = true,
    val message: String? = null,
    val comicsRepositories: List<NativeMihonRepositoryState> = emptyList(),
)

internal class SourcesViewModel(
    private val registry: ExtensionRepositoryRegistry = AppGraph.sourceRegistry,
    private val installer: SourcePackageInstaller = AppGraph.sourceInstaller,
) : ViewModel() {
    private val _state = MutableStateFlow(SourcesState())
    val state = _state.asStateFlow()
    val installing = installer.active
    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    val busy = combine(_busy, installer.active) { actions, installs -> actions + installs }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())
    private val verified = mutableMapOf<String, CachedExtensionRepository>()
    private val nativeInventory = NativeRepositoryInventory(registry)
    private val nativeFlowHolder = lazy { NativeSourceInstallFlow({ AppGraph.nativePackageInstaller }) { Profiles.activeId.value ?: "default" } }
    val nativeInstallState get() = nativeFlowHolder.value.state
    private var test: Job? = null

    init {
        val originalProfile = Profiles.activeId.value
        viewModelScope.launch {
            var previous = originalProfile
            Profiles.activeId.collect { if (it != previous) { previous = it; leaveNative() } }
        }
        viewModelScope.launch {
            SettingsStore.awaitLoaded()
            combine(registry.changes, SettingsStore.hideAdultContent, Profiles.activeId, SettingsStore.compiledSourceChoices,
                AppGraph.nativeSourcePreferences.configurationChanges) { _, _, profile, _, _ -> profile ?: "default" }.collectLatest { profile ->
                _state.update { if (it.profileId != profile) SourcesState(profileId = profile) else it }
                withContext(Dispatchers.IO) {
                    try {
                        val repositories = registry.repositories()
                        val nativeRepositories = registry.cloudStreamRepositories()
                        val comicsRepositories = registry.mihonRepositories()
                        val installed = registry.installedSources()
                        val aliases = registry.reviewedSourceAliases()
                        val native = AppGraph.nativePackages.installedSources(profile)
                        val compiled = AppGraph.compiledSources.inventory(profile)
                        val nativeAliases = AppGraph.nativePackages.reviewedSourceAliases(profile)
                        verified.keys.retainAll(repositories.map { it.trust.baseUrl }.toSet())
                        var failed = false
                        for (repository in repositories) {
                            val base = repository.trust.baseUrl
                            if (verified[base]?.repository != repository) {
                                verified.remove(base)
                                try { registry.cached(base)?.let { verified[base] = it } }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { failed = true }
                            }
                        }
                        ensureActive()
                        check((Profiles.activeId.value ?: "default") == profile)
                        val now = System.currentTimeMillis() / 1000
                        val feeds = verified.values.map { it.copy(stale = it.feed.expiresAt <= now || it.feed.state.issuedAt > now + 300) }
                        val items = sourceInventory(feeds, installed, aliases, SettingsStore.hideAdultContent.value, native, nativeAliases, compiled)
                        _state.update { it.copy(items = items, repositories = repositories, nativeRepositories = nativeRepositories, comicsRepositories = comicsRepositories,
                            inventoryRevision = it.inventoryRevision + 1, loading = false,
                            message = if (failed) "Some repository metadata could not be verified. Refresh its repository to recover." else it.message) }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        if ((Profiles.activeId.value ?: "default") == profile) _state.update {
                            it.copy(loading = false, message = "Source inventory could not be read. Your installed packages and library are preserved.")
                        }
                    }
                }
            }
        }
    }

    private fun action(key: String, failure: String, operation: suspend () -> Unit) {
        if (key in _busy.value) return
        _busy.update { it + key }
        viewModelScope.launch {
            try { operation() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _state.update { it.copy(message = failure) } }
            finally { _busy.update { it - key } }
        }
    }

    fun clearMessage() { _state.update { it.copy(message = null) } }

    fun setCompiledInstalled(item: SourceInventoryItem, installed: Boolean) = action(item.key,
        "Source choice changed or could not be saved. Your saved media and previous choice are preserved.") {
        val original = requireNotNull(item.compiled)
        check(!original.source.metadata.broken)
        SettingsStore.setCompiledSourceInstalled(item.key, installed, original.choice.lifecycle, original.profileId)
    }

    suspend fun reviewNativeRepository(address: String) = nativeInventory.review(address)
    suspend fun nativeOffers(address: String, offset: Int) = registry.cloudStreamOffers(address, offset)
    suspend fun reviewComicsRepository(address: String) = nativeInventory.reviewMihon(address)
    suspend fun comicsOffers(address: String, offset: Int) = registry.mihonOffers(address, offset)

    fun addComicsRepository(proposal: NativeMihonRepositoryProposal) = action(proposal.catalog.url,
        "Repository changed during review or could not be saved. Review it again.") { nativeInventory.add(proposal) }
    fun refreshComicsRepository(repository: NativeMihonRepositoryState) = action(repository.url,
        "Refresh failed. Previously cached Comics packages remain available.") { nativeInventory.refresh(repository) }
    fun removeComicsRepository(repository: NativeMihonRepositoryState) = action(repository.url,
        "Repository changed before removal. Refresh and try again.") { registry.removeMihonRepository(repository) }
    fun reviewComicsPackage(repository: NativeMihonRepositoryState, offer: MihonExtensionOffer) = action(offer.packageKey,
        "Package metadata changed before review. Refresh its repository and try again.") {
        withContext(Dispatchers.IO) { nativeFlowHolder.value.reviewOffer(registry.reviewMihonOffer(repository, offer.offerKey)) }
    }

    fun reviewNativePackage(repository: NativeRepositoryState, offer: CloudStreamPluginOffer) = action(offer.packageKey,
        "Package metadata changed before review. Refresh its repository and try again.") {
        withContext(Dispatchers.IO) { nativeFlowHolder.value.reviewOffer(registry.reviewCloudStreamOffer(repository, offer.offerKey)) }
    }
    fun discoverNativePackage(ticket: Long) = action("native-review:$ticket", "Package approval changed. Review it again.") {
        withContext(Dispatchers.IO) { nativeFlowHolder.value.discover(ticket, existingGrant = nativeFlowHolder.value.state.value.reuseApproval) }
    }
    fun commitNativePackage(ticket: Long, choices: Map<String, String>) = action("native-review:$ticket", "Package identity review changed. Review it again.") {
        withContext(Dispatchers.IO) { nativeFlowHolder.value.commit(ticket, choices) }
    }
    fun cancelNativeReview(ticket: Long) {
        if (!nativeFlowHolder.isInitialized()) return
        AppGraph.cleanupNativeSources {
            try { nativeFlowHolder.value.cancel(ticket) }
            catch (_: Exception) { _state.update { it.copy(message = "Package review cleanup needs another attempt. Your installed sources and library are preserved.") } }
        }
    }
    fun leaveNative() { if (nativeFlowHolder.isInitialized()) cancelNativeReview(nativeFlowHolder.value.state.value.ticket) }
    override fun onCleared() { leaveNative(); super.onCleared() }

    suspend fun nativePackageGroups(offset: Int) = AppGraph.nativePackages.packagePage(offset)
    suspend fun installedNativeSources() = AppGraph.nativePackages.installedSources(Profiles.activeId.value ?: "default")
    fun reviewInstalledNative(parent: NativeParentState, rollback: Boolean = false) = action(parent.packageKey,
        "The installed package changed or its retained bytes are unavailable. Refresh and try again.") {
        withContext(Dispatchers.IO) {
            val reuse = !rollback && installedNativeSources().any { it.source.packageKey == parent.packageKey }
            nativeFlowHolder.value.reviewInstalled(parent, rollback, reuse)
        }
    }
    fun removeNativePackage(parent: NativeParentState) = action(parent.packageKey,
        "The package changed before removal. Refresh and try again.") { AppGraph.nativePackages.uninstall(parent) }

    fun openNativeSettings(installed: NativeInstalledPackage, open: (android.content.Intent) -> Unit) = action(installed.source.packageKey,
        "Source settings could not finish or the package changed. Saved progress and settings are preserved.") {
        var visit: NativeSettingsVisit? = null
        try {
            val opened = AppGraph.nativeSettingsBroker.open(installed.profileId, installed.installation.ownerKey).also { visit = it }
            open(opened.intent)
            opened.awaitClosed()
            val current = AppGraph.nativePackages.load(installed.profileId, installed.installation.ownerKey)
            check(current.authoritySha256 == installed.authoritySha256)
            if (AppGraph.nativeSourcePreferences.configuration(installed.profileId, installed.source.packageKey) != installed.configurationRevision) {
                withContext(Dispatchers.IO) { nativeFlowHolder.value.reviewInstalled(current.parent, reuseApproval = true) }
            }
        } finally { visit?.close() }
    }

    fun addNativeRepository(proposal: NativeRepositoryProposal) = action(proposal.manifest.url,
        "Repository changed during review or could not be saved. Review it again.") { nativeInventory.add(proposal) }

    fun refreshNativeRepository(repository: NativeRepositoryState) = action(repository.manifest.url,
        "Refresh failed. Previously cached packages remain available.") { nativeInventory.refresh(repository) }

    fun refreshNativeList(repository: NativeRepositoryState, address: String) = action(address,
        "Package list refresh failed or its repository changed. Previous package metadata is preserved.") {
        nativeInventory.refreshList(repository, address)
    }

    fun removeNativeRepository(repository: NativeRepositoryState) = action(repository.manifest.url,
        "Repository changed before removal. Refresh and try again.") { registry.removeCloudStreamRepository(repository) }

    fun add(trust: ExtensionRepositoryTrust) = action(trust.baseUrl, "Repository could not be added or verified. Check its URL, publisher ID and signing key; existing trust is never reset.") {
        registry.add(trust)
        registry.refresh(trust.baseUrl)
    }

    fun refresh(repository: ExtensionRepositoryRecord) = action(repository.trust.baseUrl, "Refresh failed. The last verified inventory and installed packages remain available.") {
        registry.refresh(repository.trust.baseUrl)
    }

    fun remove(repository: ExtensionRepositoryRecord) = action(repository.trust.baseUrl, "Repository could not be removed. Refresh the inventory and try again.") {
        registry.remove(repository.trust.baseUrl)
    }

    fun rename(repository: ExtensionRepositoryRecord, name: String?) = action(repository.trust.baseUrl, "Repository name could not be saved.") {
        registry.rename(repository.trust.baseUrl, name)
    }

    fun approveTrust(previous: ExtensionRepositoryTrust, approved: ExtensionRepositoryTrust) = action(previous.baseUrl,
        "Publisher approval changed or the new keys are invalid. Refresh and review the keys again.") {
        registry.updateTrust(previous, approved)
    }

    fun install(offer: SourceOffer) = action(extensionSourceOfferKey(offer.repository.trust.baseUrl, offer.source.identity),
        "Installation failed or its offer changed. The previous package and your source choices are preserved. Refresh and try again.") {
        installer.install(offer.repository.trust.baseUrl, offer.source.identity, offer.source.entrySha256)
    }

    fun cancelInstall(owner: String) { viewModelScope.launch { installer.cancel(owner) } }

    fun approveAlias(primary: SourceInventoryItem, alternate: SourceInventoryItem) = action(primary.key,
        "Source equivalence could not be approved. Offers, installation or publisher approval changed, or these variants must remain separate.") {
        installer.cancel(primary.key); installer.cancel(alternate.key)
        fun selected(item: SourceInventoryItem): SourceOffer = requireNotNull(item.offers.firstOrNull { offer ->
            item.installation == null || item.installation.baseUrl == offer.repository.trust.baseUrl && item.installation.identity == offer.source.identity
        })
        suspend fun reviewed(item: SourceInventoryItem): ExtensionSourceReview {
            val offer = selected(item)
            val review = registry.reviewSource(offer.repository.trust.baseUrl, offer.source.identity)
            check(review.repository.trust == offer.repository.trust && review.repository.lifecycle == offer.repository.lifecycle
                && review.source.entrySha256 == offer.source.entrySha256 && review.ownerKey == item.key
                && review.installation?.lifecycle == item.installation?.lifecycle) { "Source review changed" }
            return review
        }
        val keep = reviewed(primary)
        val duplicate = reviewed(alternate)
        registry.approveSourceAlias(keep, duplicate, BuildConfig.VERSION_CODE.toLong(), android.os.Build.VERSION.SDK_INT,
            android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty(), alternate.installation?.lifecycle)
    }

    fun approveNativeAlias(primary: NativeInstalledPackage, alternate: NativeInstalledPackage) = action(primary.installation.ownerKey,
        "Source grouping changed. Refresh and review the exact origins again.") { AppGraph.nativePackages.approveSourceAlias(primary, alternate) }
    fun removeNativeAlias(primary: NativeInstalledPackage, alternate: NativeInstalledPackage) = action(primary.installation.ownerKey,
        "Source grouping changed. Refresh its origins before trying again.") { AppGraph.nativePackages.removeSourceAlias(primary, alternate) }

    fun uninstall(source: InstalledExtensionSource) = action(source.ownerKey, "The installation changed before removal. Refresh and try again.") {
        registry.uninstallSource(source.ownerKey, source.lifecycle)
    }

    fun rollback(source: InstalledExtensionSource) = action(source.ownerKey, "The previous version is unavailable, revoked or incompatible. Your current package was preserved.") {
        registry.rollbackSource(source.ownerKey, source.lifecycle, BuildConfig.VERSION_CODE.toLong(), android.os.Build.VERSION.SDK_INT,
            android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
    }

    fun enabled(item: SourceInventoryItem, enabled: Boolean) = action(item.key, "Source choices could not be saved. Your stored choices were preserved.") {
        item.builtIn?.let { source ->
            val before = SettingsStore.disabledProviders.value
            SettingsStore.setDisabledProviders(if (enabled) before - source else before + source)
        } ?: SettingsStore.setExtensionSourceEnabled(item.key, enabled)
    }

    fun prefer(item: SourceInventoryItem) = action(item.key, "Source priority could not be saved.") {
        if (item.builtIn != null) SettingsStore.setPreferredProvider(item.builtIn)
        else SettingsStore.setExtensionSourcePriority((listOf(item.key) + SettingsStore.extensionSourceChoices.value?.priority.orEmpty())
            .distinct().take(128))
    }

    fun checkRuntime(item: SourceInventoryItem) {
        stopTests()
        test = viewModelScope.launch {
            try {
                AppGraph.sourceSessions.call(item.key, "sources-runtime-check", SourceMethod.INFO, timeoutMillis = 5000)
                _state.update { it.copy(message = "Source runtime loaded successfully. Catalogue and playback availability are checked when you use the source.") }
            } catch (_: TimeoutCancellationException) {
                _state.update { it.copy(message = "Runtime check timed out. The source was retired and your saved media is unchanged.") }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _state.update { it.copy(message = "Runtime check failed or is unsupported. Your package and saved media are unchanged.") } }
        }
    }

    fun stopTests() { test?.cancel(); test = null }
}
