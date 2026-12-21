package com.anilili.data.extensions

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal class SourceWorkCancelled : CancellationException("Source work was retired")
internal class SourceQueueFull : IllegalStateException("Source request queue is full")

internal class SourceResourceAuthority(val installation: InstalledExtensionSource, val profileId: String,
    val authoritySha256: String, val configurationSha256: String) {
    override fun toString(): String = "SourceResourceAuthority"
}

internal class SourceCallResult(val installation: InstalledExtensionSource, val source: SourceDescriptor,
    val profileId: String, val authoritySha256: String, val configurationSha256: String, val value: JsonElement,
    val nativeVideo: List<SourceVideoSource>? = null, val nativeImages: SourceImageChapter? = null,
    val filters: SourceCatalogFilters? = null) {
    val resources = SourceResourceAuthority(installation, profileId, authoritySha256, configurationSha256)
    override fun toString(): String = "SourceCallResult"
}

/** Only requested installed sources execute; idle contexts close before a replacement is admitted. */
internal class SourceSessionController(
    private val registry: ExtensionRepositoryRegistry,
    conservativeMemory: Boolean,
    private val appVersionCode: Long,
    private val androidApi: Int,
    private val abi: String,
    private val profileId: () -> String,
    private val isEnabled: suspend (String) -> Boolean,
    private val settings: suspend (InstalledExtensionSource) -> JsonObject,
    preferenceChanges: Flow<*>,
    private val playing: StateFlow<Boolean>,
    private val bootstrap: suspend () -> String,
    private val host: (ExtensionPackage) -> QuickJsSourceHost = { QuickJsHostBroker(it.sourceId) },
    private val sessionFactory: SourceSessionFactory? = null,
    private val nativeRuntime: NativeSourceRuntime? = null,
    private val compiledRuntime: CompiledSourceRuntime? = null,
) {
    private val limit = if (conservativeMemory) 1 else 2
    private val imageLimit = if (conservativeMemory) 4 else 8
    private val filterLimit = if (conservativeMemory) 2 else 4
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val changed = MutableStateFlow(0L)
    private val _foregroundBusy = MutableStateFlow(false)
    val foregroundBusy = _foregroundBusy.asStateFlow()
    private val entries = linkedMapOf<Pair<String, String>, Entry>()
    private val requests = linkedMapOf<Job, Request>()
    private val imageLock = Any()
    private val imageChapters = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SourceImageChapter, Boolean>())
    private val filterSnapshots = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SourceCatalogFilters, Boolean>())
    private val browserVisits = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CompiledSourceBrowserVisit, Boolean>())
    @Volatile private var closed = false
    @Volatile private var paused = false
    @Volatile private var settingsOwner: Any? = null

    private fun requireAvailable() {
        check(!closed && !paused) { "Source controller is unavailable during profile handoff" }
        check(settingsOwner == null) { "Close source settings before browsing or playback" }
    }

    private class Entry(val key: Pair<String, String>) {
        val use = Mutex()
        var references = 0
        var retiring = false
        @Volatile var session: SourceSession? = null
        @Volatile var binding: Binding? = null
    }
    private data class Binding(val installation: InstalledExtensionSource, val authority: String, val configuration: String)
    private class Execution(val signed: InstalledExtensionPackage?, val native: NativeInstalledPackage?, val compiled: CompiledInstalledSource? = null) {
        val installation get() = signed?.installation ?: native?.installation ?: requireNotNull(compiled).installation
        val source: SourceDescriptor get() = signed?.artifacts?.source ?: native?.source ?: requireNotNull(compiled).source
        val authoritySha256 get() = signed?.authoritySha256 ?: native?.authoritySha256 ?: requireNotNull(compiled).authoritySha256
    }
    private class Request(val job: Job, val key: Pair<String, String>, val route: String, val background: Boolean) {
        var entry: Entry? = null
    }

    init {
        scope.launch {
            playing.collect { active ->
                mutex.withLock {
                    if (active) requests.values.filter { it.background }.forEach { it.job.cancel(SourceWorkCancelled()) }
                    signal()
                }
            }
        }
        scope.launch {
            val settingsChanges = merge(preferenceChanges.map { Unit }, nativeRuntime?.configurationChanges?.map { Unit } ?: emptyFlow(),
                compiledRuntime?.configurationChanges?.map { Unit } ?: emptyFlow())
            combine(registry.changes, settingsChanges) { _, _ -> Unit }.collect {
                val active = mutex.withLock { entries.values.filter { !it.retiring && it.binding != null } }
                for (entry in active) {
                    val before = entry.binding ?: continue
                    val valid = try {
                        entry.key.first == profileId() && isEnabled(entry.key.second)
                            && installedAuthority(entry.key.second) == before.authority
                            && configuration(configurationValues(before.installation)) == before.configuration
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                    if (!valid) invalidate(entry, before)
                }
                for (chapter in synchronized(imageLock) { imageChapters.toList() }) {
                    try { chapter.validate() }
                    catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive(); chapter.closeAndJoin() }
                    catch (_: Exception) { chapter.closeAndJoin() }
                }
                for (filters in synchronized(imageLock) { filterSnapshots.toList() }) {
                    try { filters.validate() }
                    catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive(); filters.closeAndJoin() }
                    catch (_: Exception) { filters.closeAndJoin() }
                }
                for (browser in synchronized(imageLock) { browserVisits.toList() }) {
                    try { browser.validate() }
                    catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive(); runCatching { browser.closeAndJoin() } }
                    catch (_: Exception) { runCatching { browser.closeAndJoin() } }
                }
            }
        }
    }

    suspend fun call(ownerKey: String, route: String, method: SourceMethod,
        arguments: JsonArray = JsonArray(emptyList()), background: Boolean = false, timeoutMillis: Int = 15_000): JsonElement =
        callWithReceipt(ownerKey, route, method, arguments, background, timeoutMillis).let {
            if (it.nativeImages != null) { it.nativeImages.closeAndJoin(); throw SourceMethodUnavailable(method) }
            if (it.filters != null) { it.filters.closeAndJoin(); throw SourceMethodUnavailable(method) }
            it.value
        }

    suspend fun observeVideoWithReceipt(ownerKey: String, route: String, arguments: JsonArray,
        expectedMedia: com.anilili.data.model.MediaRef, expectedProfile: String, expectedConfiguration: String,
        expectedAuthority: SourceResourceAuthority? = null,
        onUpdate: suspend (SourceCallResult) -> Unit) {
        callWithReceipt(ownerKey, route, SourceMethod.STREAMS, arguments, timeoutMillis = 60_000,
            expectedMedia = expectedMedia, expectedProfile = expectedProfile, expectedConfiguration = expectedConfiguration, onVideo = onUpdate,
            expectedAuthority = expectedAuthority)
    }

    suspend fun requireCurrent(result: SourceCallResult) = requireCurrent(result.resources)

    suspend fun compiledBrowserTarget(request: CompiledBrowserRequest): CompiledInstalledSource {
        request.requireFresh(); requireCurrent(request.authority)
        return requireNotNull(compiledRuntime?.load(request.authority.profileId, request.authority.installation.ownerKey))
            .also { request.requireOriginal(it); requireCurrent(request.authority) }
    }

    /** The existing exclusive settings admission owns visible source-browser work too. */
    suspend fun retainCompiledBrowser(visit: CompiledSourceBrowserVisit) = mutex.withLock {
        val token = requireNotNull(settingsOwner) { "Source browser needs exclusive admission" }
        val runtime = requireNotNull(compiledRuntime)
        suspend fun current() {
            check(!closed && !paused && settingsOwner === token && visit.profileId == profileId())
            check(isEnabled(visit.ownerKey))
            check(visit.belongsTo(requireNotNull(runtime.load(visit.profileId, visit.ownerKey))))
        }
        current()
        visit.admit(::current, register = {
            synchronized(imageLock) { check(browserVisits.isEmpty()); browserVisits.add(visit) }
        }, onRemoved = { synchronized(imageLock) { browserVisits.remove(visit) } })
    }

    /** A temporary SDK artwork handle, through normal admission; generic transport is unchanged. */
    suspend fun copyManagedArtwork(image: SourcePageImage, output: java.io.OutputStream): Boolean {
        val authority = requireNotNull(image.authority)
        if (!authority.installation.identity.startsWith("kotatsu:")) return false
        require(image.native == null)
        requireCurrent(authority)
        val arguments = buildJsonArray { add(buildJsonObject {
            put("url", image.url)
            put("headers", buildJsonObject { image.headers.names().forEach { put(it, image.headers.values(it).joinToString(", ")) } })
        }) }
        val result = callWithReceipt(authority.installation.ownerKey, "compiled-artwork", SourceMethod.ARTWORK, arguments,
            background = true, expectedProfile = authority.profileId, expectedConfiguration = authority.configurationSha256)
        val chapter = requireNotNull(result.nativeImages)
        try {
            check(result.installation == authority.installation && result.authoritySha256 == authority.authoritySha256)
            requireCurrent(authority)
            chapter.copy(0, output)
            requireCurrent(authority)
            return true
        } finally { withContext(NonCancellable) { chapter.closeAndJoin() } }
    }

    /** Public inventory only. Saved titles retain their exact owner across engine types. */
    suspend fun installedSources(expectedProfile: String): List<InstalledExtensionSource> {
        check(expectedProfile == profileId()) { "Source inventory profile changed" }
        val installed = registry.installedSources() + nativeRuntime?.installedSources(expectedProfile).orEmpty() +
            compiledRuntime?.installedSources(expectedProfile).orEmpty()
        check(expectedProfile == profileId()) { "Source inventory profile changed" }
        return installed
    }

    suspend fun resourceAuthority(installation: InstalledExtensionSource, expectedProfile: String,
        expectedConfiguration: String): SourceResourceAuthority {
        requireAvailable()
        check(expectedProfile == profileId() && installedSources(expectedProfile).any { it == installation }) {
            "Source installation changed"
        }
        return SourceResourceAuthority(installation, expectedProfile, installedAuthority(installation.ownerKey),
            expectedConfiguration).also { requireCurrent(it) }
    }

    /** Streaming gets a fresh private native lease; SDK discovery/resolve handles have already closed. */
    suspend fun videoTransport(result: SourceVideoResult, index: Int, verifyAccount: suspend () -> Unit): SourceVideoTransport {
        requireCurrent(result.authority); verifyAccount()
        val source = result.sources[index]
        val privateContext = nativeResourceContext(result.authority)
        try {
            requireCurrent(result.authority); verifyAccount()
            return SourceVideoTransport(source, { requireCurrent(result.authority); verifyAccount() }, privateContext = privateContext)
        } catch (failure: Throwable) {
            try { privateContext?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    /** Image and streaming requests share exact native authority without reloading SDK code. */
    suspend fun nativeResourceContext(authority: SourceResourceAuthority): NativePlaybackContext? {
        requireCurrent(authority)
        val context = nativeRuntime?.playback(authority) { requireCurrent(authority) }
        try { requireCurrent(authority); return context }
        catch (failure: Throwable) {
            try { context?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    suspend fun requireCurrent(result: SourceResourceAuthority) {
        requireAvailable()
        check(result.profileId == profileId() && isEnabled(result.installation.ownerKey)
            && installedAuthority(result.installation.ownerKey) == result.authoritySha256
            && configuration(configurationValues(result.installation)) == result.configurationSha256) { "Source result is no longer current" }
        requireAvailable()
    }

    suspend fun callWithReceipt(ownerKey: String, route: String, method: SourceMethod,
        arguments: JsonArray = JsonArray(emptyList()), background: Boolean = false, timeoutMillis: Int = 15_000,
        expectedMedia: com.anilili.data.model.MediaRef? = null, expectedProfile: String? = null, expectedConfiguration: String? = null,
        onVideo: (suspend (SourceCallResult) -> Unit)? = null, filters: SourceCatalogFilterSelection? = null,
        expectedAuthority: SourceResourceAuthority? = null): SourceCallResult {
        var produced: SourceImageChapter? = null
        var producedFilters: SourceCatalogFilters? = null
        try { return withContext(Dispatchers.Default) {
            require(EXTENSION_HASH.matches(ownerKey) && route.length in 1..128 && route.none { it < ' ' })
            require(timeoutMillis in 1..60_000)
            require(onVideo == null || method == SourceMethod.STREAMS)
            expectedAuthority?.let { require(it.installation.ownerKey == ownerKey) }
            if (filters != null) {
                require(method in setOf(SourceMethod.SEARCH, SourceMethod.POPULAR))
                filters.snapshot.validate()
                require(filters.snapshot.resources().installation.ownerKey == ownerKey)
            }
            // Bound caller-owned payloads before admitting a waiting request.
            require(extensionCanonical(arguments).size <= 1024 * 1024)
            coroutineScope {
                val request = Request(currentCoroutineContext().job, profileId() to ownerKey, route, background)
                check(expectedProfile == null || request.key.first == expectedProfile) { "Source request profile changed" }
                check(expectedAuthority == null || expectedAuthority.profileId == request.key.first) { "Source locator profile changed" }
                mutex.withLock {
                    requireAvailable()
                    if (background && playing.value) throw SourceWorkCancelled()
                    if (requests.size >= limit + 8) throw SourceQueueFull()
                    requests[request.job] = request
                    if (!background) requests.values.filter { it.background }.forEach { it.job.cancel(SourceWorkCancelled()) }
                    signal()
                }
                try {
                    withSourceOperationTimeout(timeoutMillis) {
                        val entry = acquire(request)
                        entry.use.withLock {
                            ensureActive()
                            check(request.key.first == profileId() && isEnabled(ownerKey)) { "Source is disabled or profile changed" }
                            val compiled = compiledRuntime?.load(request.key.first, ownerKey)
                            val native = if (compiled == null) nativeRuntime?.load(request.key.first, ownerKey) else null
                            val installed = when {
                                compiled != null -> Execution(null, null, compiled)
                                native != null -> Execution(null, native)
                                else -> Execution(registry.loadInstalledPackage(ownerKey, appVersionCode, androidApi, abi), null)
                            }
                            check(method != SourceMethod.ARTWORK || installed.compiled != null) { "Managed artwork requires its compiled backend" }
                            check(method != SourceMethod.SELECTED_LINK || installed.compiled != null) { "Selected links require their compiled backend" }
                            if (filters != null) {
                                require(when (val snapshot = filters.snapshot) {
                                    is KotatsuCatalogFilters -> installed.compiled?.let { snapshot.belongsTo(it) } == true
                                    is MihonCatalogFilters -> installed.native?.let { snapshot.belongsTo(it) } == true
                                    else -> false
                                })
                                filters.snapshot.validate()
                            }
                            expectedMedia?.let { SourceCatalogOrigin(installed.installation.baseUrl, installed.source).requireOwned(it) }
                            val values = configurationValues(installed.installation)
                            check(expectedConfiguration == null || configuration(values) == expectedConfiguration) { "Source request configuration changed" }
                            val binding = Binding(installed.installation, installed.authoritySha256, configuration(values))
                            expectedAuthority?.let { original ->
                                check(original.installation == installed.installation && original.authoritySha256 == binding.authority
                                    && original.configurationSha256 == binding.configuration) { "Source locator installation changed" }
                            }
                            if (entry.binding != binding) {
                                entry.session?.close()
                                entry.session = null
                                entry.session = prepare(installed, values)
                                entry.binding = binding
                            }
                            // A settings/approval change during preparation cannot start stale source code.
                            check(request.key.first == profileId() && isEnabled(ownerKey)
                                && installedAuthority(ownerKey) == binding.authority
                                && configuration(configurationValues(installed.installation)) == binding.configuration) { "Source changed during preparation" }
                            ensureActive()
                            if (background && playing.value) throw SourceWorkCancelled()
                            suspend fun accept(invocation: SourceInvocation): SourceCallResult {
                                val images = (invocation as? SourceInvocation.NativeImages)?.chapter
                                val catalogueFilters = (invocation as? SourceInvocation.Filters)?.snapshot
                                produced = images
                                producedFilters = catalogueFilters
                                check(catalogueFilters == null || method == SourceMethod.FILTERS && when (catalogueFilters) {
                                    is KotatsuCatalogFilters -> installed.compiled?.let { catalogueFilters.belongsTo(it) } == true
                                    is MihonCatalogFilters -> installed.native?.let { catalogueFilters.belongsTo(it) } == true
                                    else -> false
                                }) {
                                    "Source filters require their original installed execution"
                                }
                                check(images == null || when (images) {
                                    is MihonImageChapter -> method == SourceMethod.PAGES && installed.native?.let { images.belongsTo(it) } == true
                                    is KotatsuImageChapter -> method in setOf(SourceMethod.PAGES, SourceMethod.ARTWORK)
                                        && installed.compiled?.let { images.belongsTo(it) } == true
                                    else -> false
                                }) {
                                    "Typed native images require their original installed execution"
                                }
                                check(invocation !is SourceInvocation.NativeVideo || installed.native != null && method == SourceMethod.STREAMS) {
                                    "Typed native resources require installed native execution"
                                }
                                val result = SourceCallResult(installed.installation, installed.source, request.key.first,
                                    installed.authoritySha256, binding.configuration, (invocation as? SourceInvocation.Json)?.value ?: JsonNull,
                                    (invocation as? SourceInvocation.NativeVideo)?.sources, images, catalogueFilters)
                                if (catalogueFilters != null) {
                                    catalogueFilters.bind(result.resources, { requireCurrent(result) }, {
                                        synchronized(imageLock) { filterSnapshots.remove(catalogueFilters) }
                                    })
                                    synchronized(imageLock) {
                                        requireAvailable(); check(filterSnapshots.size < filterLimit) { "Open source filter limit" }
                                        filterSnapshots.add(catalogueFilters)
                                    }
                                }
                                if (images != null) {
                                    images.bind(result.resources, { requireCurrent(result) }, { synchronized(imageLock) { imageChapters.remove(images) } })
                                    synchronized(imageLock) {
                                        requireAvailable(); check(imageChapters.size < imageLimit) { "Open Comics chapter limit" }
                                        imageChapters.add(images)
                                    }
                                }
                                requireCurrent(result); ensureActive()
                                onVideo?.invoke(result)
                                ensureActive()
                                return result
                            }
                            val session = requireNotNull(entry.session)
                            try { if (onVideo == null) accept(session.invokeFiltered(method, arguments, timeoutMillis, filters)) else {
                                var last: SourceCallResult? = null
                                session.observeVideo(arguments, timeoutMillis).collect { last = accept(it) }
                                requireNotNull(last) { "Source resolver returned no snapshot" }
                            } } catch (failure: KotatsuBrowserRequired) {
                                val compiledSource = installed.compiled
                                if (background || compiledSource == null || failure.purpose != KotatsuBrowserPurpose.ACTION) throw failure
                                val authority = SourceResourceAuthority(installed.installation, request.key.first,
                                    installed.authoritySha256, binding.configuration)
                                requireCurrent(authority)
                                throw SourceBrowserActionRequired(CompiledBrowserRequest.issue(compiledSource, authority, failure, method))
                            }
                        }
                    }
                } finally { release(request) }
            }
        } } catch (failure: Throwable) { withContext(NonCancellable) { producedFilters?.closeAndJoin(); produced?.closeAndJoin() }; throw failure }
    }

    suspend fun cancelRoute(route: String) {
        mutex.withLock { requests.values.filter { it.route == route }.forEach { it.job.cancel(SourceWorkCancelled()) } }
    }

    private suspend fun installedAuthority(owner: String): String = compiledRuntime?.load(profileId(), owner)?.authoritySha256
        ?: nativeRuntime?.load(profileId(), owner)?.authoritySha256
        ?: registry.installedAuthority(owner)

    private suspend fun configurationValues(installation: InstalledExtensionSource): JsonObject =
        if (installation.identity.startsWith("kotatsu:")) requireNotNull(compiledRuntime).configuration(profileId(), installation.ownerKey)
        else if (installation.identity.startsWith("cloudstream:") || installation.identity.startsWith("mihon:"))
            requireNotNull(nativeRuntime).configuration(profileId(), installation.ownerKey)
        else settings(installation)

    private suspend fun prepare(installed: Execution, values: JsonObject): SourceSession {
        installed.compiled?.let { return requireNotNull(compiledRuntime).prepare(it) }
        installed.native?.let { return requireNotNull(nativeRuntime).prepare(it) }
        val signed = requireNotNull(installed.signed)
        sessionFactory?.let { return it.create(signed, values) }
        val sourceHost = host(signed.artifacts.source)
        try {
            return QuickJsSourceSession(signed.artifacts.source, signed.artifacts.codeBytes(), bootstrap(), values, sourceHost)
        } catch (failure: Throwable) { sourceHost.close(); throw failure }
    }

    suspend fun close() = withContext(NonCancellable) {
        val jobs = mutex.withLock {
            closed = true
            requests.keys.toList().also { list -> list.forEach { it.cancel(SourceWorkCancelled()) }; signal() }
        }
        closeOwnedSourceResources(); jobs.joinAll()
        scope.coroutineContext.job.cancelAndJoin()
    }

    /** Freeze admission and await owned cleanup before profile credentials/settings can move. */
    suspend fun pauseForProfileSwitch(revokePrivateContexts: () -> Unit = {}) = withContext(NonCancellable) {
        val jobs = mutex.withLock {
            paused = true
            requests.keys.toList().also { list -> list.forEach { it.cancel(SourceWorkCancelled()) }; signal() }
        }
        try { revokePrivateContexts() } finally { closeOwnedSourceResources(); jobs.joinAll() }
    }

    suspend fun resumeAfterFailedProfileSwitch() = mutex.withLock {
        if (!closed) { paused = false; signal() }
    }

    /** Separate from the profile barrier: releasing settings never resumes a paused/closed profile.
     * The product owner captures and flushes playback before freezing, then holds this through
     * actual UI process death; changed configuration still requires same-code rediscovery before
     * the native runtime accepts another source call. Cancellation drains before release too.
     */
    suspend fun freezeForSettings(): NativeSettingsAdmission {
        val token = Any()
        val jobs = mutex.withLock {
            requireAvailable(); settingsOwner = token
            requests.keys.toList().also { list -> list.forEach { it.cancel(SourceWorkCancelled()) }; signal() }
        }
        suspend fun releaseOwner() = withContext(NonCancellable) { mutex.withLock {
            if (settingsOwner === token) { settingsOwner = null; signal() }
        } }
        try {
            closeOwnedSourceResources(); jobs.joinAll(); currentCoroutineContext().ensureActive()
            return NativeSettingsAdmission { releaseOwner() }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { try { jobs.joinAll() } finally { releaseOwner() } }
            throw failure
        }
    }

    private fun configuration(value: JsonObject): String = extensionSha256(extensionCanonical(value).also {
        extensionJson(it, 32768)
    })

    private suspend fun closeOwnedSourceResources() {
        val browsers = synchronized(imageLock) { browserVisits.toList() }
        browsers.forEach { it.close() }; browsers.forEach { it.closeAndJoin() }
        val filters = synchronized(imageLock) { filterSnapshots.toList() }
        filters.forEach { it.close() }; filters.forEach { it.closeAndJoin() }
        val chapters = synchronized(imageLock) { imageChapters.toList() }
        chapters.forEach { it.close() }; chapters.forEach { it.closeAndJoin() }
    }

    private fun signal() {
        _foregroundBusy.value = requests.values.any { !it.background && it.job.isActive }
        changed.value += 1
    }

    private suspend fun acquire(request: Request): Entry {
        while (true) {
            currentCoroutineContext().ensureActive()
            var granted: Entry? = null
            val version = mutex.withLock {
                requireAvailable()
                val foreground = requests.values.any { !it.background && it.job.isActive }
                if (!request.background || !foreground && !playing.value) {
                    val existing = entries[request.key]
                    if (existing != null && !existing.retiring) granted = existing
                    else if (existing == null && entries.size < limit) {
                        val first = requests.values.firstOrNull { it.entry == null && it.job.isActive && (!it.background || !foreground) }
                        if (first === request) granted = Entry(request.key).also { entries[request.key] = it }
                    }
                }
                granted?.let { it.references++; request.entry = it; signal() }
                changed.value
            }
            granted?.let { return it }
            changed.first { it != version }
        }
    }

    private suspend fun invalidate(entry: Entry, binding: Binding) {
        mutex.withLock {
            if (entries[entry.key] !== entry || entry.binding !== binding) return@withLock
            entry.retiring = true
            requests.values.filter { it.entry === entry || it.key == entry.key }.forEach { it.job.cancel(SourceWorkCancelled()) }
            signal()
        }
    }

    private suspend fun release(request: Request) = withContext(NonCancellable) {
        val retire = mutex.withLock {
            requests.remove(request.job)
            request.entry?.takeIf { --it.references == 0 }?.also { it.retiring = true }.also { signal() }
        }
        if (retire != null) {
            try { retire.session?.close() }
            finally {
                mutex.withLock { entries.remove(retire.key, retire); signal() }
            }
        }
    }
}
