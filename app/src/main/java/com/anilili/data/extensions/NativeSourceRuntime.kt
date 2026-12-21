package com.anilili.data.extensions

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.withLock

/** Native dispatch reuses the registry, private owner and controller; preparation does not load code. */
internal class NativeSourceRuntime(private val packages: NativePackageStore, private val preferences: NativeSourcePreferences,
    private val files: NativeExtensionFiles, private val loader: CloudStreamPluginLoader,
    private val mihonLoader: MihonPluginLoader? = null, private val mihonInspector: MihonArchiveInspector? = null) {
    private val mihonSessions by lazy { MihonSourceSessions(preferences, files, requireNotNull(mihonLoader), requireNotNull(mihonInspector)) { expected ->
        val actual = requireNotNull(load(expected.profileId, expected.installation.ownerKey))
        check(actual.authoritySha256 == expected.authoritySha256) { "Comics package approval changed" }
    } }
    val configurationChanges get() = preferences.configurationChanges
    suspend fun installedSources(profile: String): List<InstalledExtensionSource> =
        packages.installedSources(profile).map { it.installation }
    suspend fun load(profile: String, owner: String): NativeInstalledPackage? {
        if (!packages.containsSource(profile, owner)) return null
        return packages.load(profile, owner).also {
            check(preferences.configuration(profile, it.source.packageKey) == it.configurationRevision) { "Native settings changed; rediscovery is required" }
        }
    }
    suspend fun configuration(profile: String, owner: String): JsonObject {
        val installed = requireNotNull(load(profile, owner)) { "Native source is unavailable" }
        return buildJsonObject { put("nativeConfigurationRevision", installed.configurationRevision) }
    }
    fun prepare(installed: NativeInstalledPackage): SourceSession = NativeSession(installed)

    suspend fun playback(authority: SourceResourceAuthority, verify: suspend () -> Unit = {}): NativePlaybackContext? {
        val installed = load(authority.profileId, authority.installation.ownerKey) ?: return null
        check(installed.authoritySha256 == authority.authoritySha256) { "Native playback approval changed" }
        val context = preferences.open(installed.profileId, installed.source.packageKey)
        try {
            check(context.stamp().configurationRevision == installed.configurationRevision)
            check(load(installed.profileId, installed.installation.ownerKey)?.authoritySha256 == installed.authoritySha256)
            currentCoroutineContext().ensureActive()
            return NativePlaybackContext(context, verify)
        } catch (failure: Throwable) {
            try { context.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private inner class NativeSession(private val installed: NativeInstalledPackage) : SourceSession {
        private val lock = Any()
        private var closed = false
        private val work = mutableMapOf<Job, NativeSourcePreferences.NativePreferenceContext?>()
        private val mihonUse = kotlinx.coroutines.sync.Mutex()
        private var mihonLease: MihonSourceSessions.Lease? = null
        private suspend fun current() {
            synchronized(lock) { check(!closed) { "Native source session ended" } }
            val actual = requireNotNull(load(installed.profileId, installed.installation.ownerKey))
            check(actual.authoritySha256 == installed.authoritySha256) { "Native source installation changed" }
            currentCoroutineContext().ensureActive()
        }
        override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement =
            if (installed.source.engine == "mihon") invokeMihon(method, arguments, timeoutMillis) { execution, _ ->
                    execution.loaded.withSource(installed.source) { api -> mihonCall(api, installed.source, method, arguments) }
                        .also { require(extensionCanonical(it).size <= 4 * 1024 * 1024) }
            } else invokeOwned(method, arguments, timeoutMillis) { loaded ->
                loaded.call(installed.source, method, arguments).also { require(extensionCanonical(it).size <= 4 * 1024 * 1024) }
            }

        override suspend fun invoke(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): SourceInvocation =
            if (method == SourceMethod.PAGES && installed.source.engine == "mihon") images(arguments, timeoutMillis)
            else if (method == SourceMethod.FILTERS && installed.source.engine == "mihon") filters(arguments, timeoutMillis)
            else if (method == SourceMethod.STREAMS) invokeOwned(method, arguments, timeoutMillis) { loaded ->
                SourceInvocation.NativeVideo(loaded.video(installed.source, arguments))
            } else SourceInvocation.Json(call(method, arguments, timeoutMillis))

        override suspend fun invokeFiltered(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int,
            filters: SourceCatalogFilterSelection?): SourceInvocation = coroutineScope {
            if (filters == null) return@coroutineScope invoke(method, arguments, timeoutMillis)
            require(installed.source.engine == "mihon" && method == SourceMethod.SEARCH) { "Mihon filters apply to the search catalogue" }
            val snapshot = requireNotNull(filters.snapshot as? MihonCatalogFilters)
            require(snapshot.belongsTo(installed) && timeoutMillis in 1..60_000 && extensionCanonical(arguments).size <= 1024 * 1024)
            val job = currentCoroutineContext().job
            synchronized(lock) { check(!closed && job !in work); work[job] = null }
            try { withTimeout(timeoutMillis.toLong()) {
                current()
                SourceInvocation.Json(snapshot.search(filters, arguments[0].extensionString(512), arguments[1].extensionInteger(1, 10_000).toInt(), ::current)
                    .also { require(extensionCanonical(it).size <= 4 * 1024 * 1024) })
            } } finally { synchronized(lock) { work.remove(job) } }
        }

        private suspend fun filters(arguments: JsonArray, timeoutMillis: Int): SourceInvocation {
            var retained: MihonSourceSessions.Lease? = null
            var pending: MihonCatalogFilters? = null
            try {
                return invokeMihon(SourceMethod.FILTERS, arguments, timeoutMillis) { execution, root ->
                    execution.loaded.withSource(installed.source) { api ->
                        currentCoroutineContext().ensureActive()
                        val lease = root.retain().also { retained = it }
                        MihonCatalogFilters.load(installed, lease, execution.id, api).also { pending = it }
                    }
                }.let { SourceInvocation.Filters(it) }
            } catch (failure: Throwable) {
                withContext(NonCancellable) { pending?.closeAndJoin() ?: retained?.close() }; throw failure
            }
        }

        private suspend fun images(arguments: JsonArray, timeoutMillis: Int): SourceInvocation {
            var pending: MihonImageChapter? = null
            var retained: MihonSourceSessions.Lease? = null
            try {
                return invokeMihon(SourceMethod.PAGES, arguments, timeoutMillis) { execution, root ->
                    val request = MihonCatalogLocator.chapterRequest(installed.source, arguments[0].extensionString(8192))
                    execution.loaded.withSource(installed.source) { api ->
                        val pages = MihonImageChapter.pages(api, installed.source, request)
                        currentCoroutineContext().ensureActive()
                        val lease = root.retain().also { retained = it }
                        MihonImageChapter(installed, lease, execution.id, request.id, pages) {
                            val actual = requireNotNull(load(installed.profileId, installed.installation.ownerKey))
                            check(actual.authoritySha256 == installed.authoritySha256)
                        }.also { pending = it }
                    }
                }.let { SourceInvocation.NativeImages(it) }
            } catch (failure: Throwable) {
                withContext(NonCancellable) { pending?.closeAndJoin() ?: retained?.close() }; throw failure
            }
        }

        override fun observeVideo(arguments: JsonArray, timeoutMillis: Int): Flow<SourceInvocation> = channelFlow {
            invokeOwned(SourceMethod.STREAMS, arguments, timeoutMillis) { loaded ->
                loaded.observeVideo(installed.source, arguments) { send(SourceInvocation.NativeVideo(it)) }
            }
        }.buffer(Channel.CONFLATED)

        private suspend fun <T> invokeMihon(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int,
            action: suspend (MihonSourceSessions.Execution, MihonSourceSessions.Lease) -> T): T = coroutineScope {
            require(timeoutMillis in 1..60000 && extensionCanonical(arguments).size <= 1024 * 1024)
            // getFilterList already participates in ordinary Mihon search; older installed
            // discovery metadata need not be rewritten to expose its optional typed UI.
            method.capability?.let { require(method == SourceMethod.FILTERS || it in installed.source.capabilities) }
            val job = currentCoroutineContext().job
            synchronized(lock) { check(!closed && job !in work); work[job] = null }
            try { withTimeout(timeoutMillis.toLong()) {
                current()
                val lease = mihonUse.withLock {
                    synchronized(lock) { check(!closed) }
                    mihonLease?.takeIf { it.current } ?: run {
                        mihonLease?.close(); mihonLease = null
                        mihonSessions.acquire(installed).also { mihonLease = it }
                    }
                }
                lease.execute(::current) { execution -> action(execution, lease) }
            } } catch (_: NotImplementedError) { throw SourceMethodUnavailable(method) }
            catch (_: LinkageError) { throw IllegalStateException("Native source requires an incompatible API") }
            finally { synchronized(lock) { work.remove(job) } }
        }

        private suspend fun <T> invokeOwned(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int,
            action: suspend (CloudStreamPluginLoader.Loaded) -> T): T = withOwner(method, arguments, timeoutMillis) { context, network, code ->
            require(code.engine == "cloudstream")
            val archive = CloudStreamArchive.inspect(files, code.artifact, code.entryClass, code.nativeVersion)
            require(archive.requiresResources == code.requiresResources)
            loader.withPlugin(archive, code.packageKey, context, requireCurrent = { context.requireCurrent(); current() },
                network = network.client, browser = NativeSourceBrowserFactory(context, browserProfiles = packages.browserProfiles), action = action)
        }

        private suspend fun <T> withOwner(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int,
            action: suspend (NativeSourcePreferences.NativePreferenceContext, NativeSourceNetwork, NativePackageCode) -> T): T = coroutineScope {
            require(timeoutMillis in 1..60000 && extensionCanonical(arguments).size <= 1024 * 1024)
            method.capability?.let { require(it in installed.source.capabilities) }
            val job = currentCoroutineContext().job
            synchronized(lock) { check(!closed && job !in work); work[job] = null }
            var context: NativeSourcePreferences.NativePreferenceContext? = null
            try {
                withTimeout(timeoutMillis.toLong()) {
                    current()
                    val privateContext = preferences.open(installed.profileId, installed.source.packageKey).also { context = it }
                    synchronized(lock) { check(!closed); work[job] = privateContext }
                    check(privateContext.stamp().configurationRevision == installed.configurationRevision)
                    val code = requireNotNull(installed.parent.currentCode)
                    NativeSourceNetwork(privateContext).use { network ->
                        action(privateContext, network, code)
                    }
                }
            } catch (_: NotImplementedError) {
                throw SourceMethodUnavailable(method)
            } catch (_: LinkageError) {
                throw IllegalStateException("Native source requires an incompatible API")
            } finally {
                try { context?.close() } finally { synchronized(lock) { work.remove(job) } }
            }
        }
        override suspend fun close(): Unit = withContext(NonCancellable) {
            val active = synchronized(lock) { closed = true; work.toMap() }
            active.keys.forEach { it.cancel(SourceWorkCancelled()) }
            var failure: Throwable? = null
            try { active.values.filterNotNull().forEach {
                try { it.close() } catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup) }
            } }
            finally {
                try { mihonUse.withLock { mihonLease.also { mihonLease = null } }?.close() }
                finally { active.keys.joinAll() }
            }
            failure?.let { throw it }
            Unit
        }
    }
}
