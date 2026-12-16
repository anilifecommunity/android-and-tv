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

internal class SourceCallResult(val installation: InstalledExtensionSource, val source: ExtensionPackage,
    val profileId: String, val authoritySha256: String, val configurationSha256: String, val value: JsonElement) {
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
) {
    private val limit = if (conservativeMemory) 1 else 2
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val changed = MutableStateFlow(0L)
    private val _foregroundBusy = MutableStateFlow(false)
    val foregroundBusy = _foregroundBusy.asStateFlow()
    private val entries = linkedMapOf<Pair<String, String>, Entry>()
    private val requests = linkedMapOf<Job, Request>()
    private var closed = false

    private class Entry(val key: Pair<String, String>) {
        val use = Mutex()
        var references = 0
        var retiring = false
        @Volatile var session: QuickJsSourceSession? = null
        @Volatile var binding: Binding? = null
    }
    private data class Binding(val installation: InstalledExtensionSource, val authority: String, val configuration: String)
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
            combine(registry.changes, preferenceChanges) { _, _ -> Unit }.collect {
                val active = mutex.withLock { entries.values.filter { !it.retiring && it.binding != null } }
                for (entry in active) {
                    val before = entry.binding ?: continue
                    val valid = try {
                        entry.key.first == profileId() && isEnabled(entry.key.second)
                            && registry.installedAuthority(entry.key.second) == before.authority
                            && configuration(settings(before.installation)) == before.configuration
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                    if (!valid) invalidate(entry, before)
                }
            }
        }
    }

    suspend fun call(ownerKey: String, route: String, method: SourceMethod,
        arguments: JsonArray = JsonArray(emptyList()), background: Boolean = false, timeoutMillis: Int = 15_000): JsonElement =
        callWithReceipt(ownerKey, route, method, arguments, background, timeoutMillis).value

    suspend fun requireCurrent(result: SourceCallResult) = requireCurrent(result.resources)

    suspend fun requireCurrent(result: SourceResourceAuthority) {
        check(result.profileId == profileId() && isEnabled(result.installation.ownerKey)
            && registry.installedAuthority(result.installation.ownerKey) == result.authoritySha256
            && configuration(settings(result.installation)) == result.configurationSha256) { "Source result is no longer current" }
    }

    suspend fun callWithReceipt(ownerKey: String, route: String, method: SourceMethod,
        arguments: JsonArray = JsonArray(emptyList()), background: Boolean = false, timeoutMillis: Int = 15_000,
        expectedMedia: com.anilili.data.model.MediaRef? = null, expectedProfile: String? = null, expectedConfiguration: String? = null): SourceCallResult =
        withContext(Dispatchers.Default) {
            require(EXTENSION_HASH.matches(ownerKey) && route.length in 1..128 && route.none { it < ' ' })
            require(timeoutMillis in 1..60_000)
            // Bound caller-owned payloads before admitting a waiting request.
            require(extensionCanonical(arguments).size <= 1024 * 1024)
            coroutineScope {
                val request = Request(currentCoroutineContext().job, profileId() to ownerKey, route, background)
                check(expectedProfile == null || request.key.first == expectedProfile) { "Source request profile changed" }
                mutex.withLock {
                    check(!closed) { "Source controller is closed" }
                    if (background && playing.value) throw SourceWorkCancelled()
                    if (requests.size >= limit + 8) throw SourceQueueFull()
                    requests[request.job] = request
                    if (!background) requests.values.filter { it.background }.forEach { it.job.cancel(SourceWorkCancelled()) }
                    signal()
                }
                try {
                    withTimeout(timeoutMillis.toLong()) {
                        val entry = acquire(request)
                        entry.use.withLock {
                            ensureActive()
                            check(request.key.first == profileId() && isEnabled(ownerKey)) { "Source is disabled or profile changed" }
                            val installed = registry.loadInstalledPackage(ownerKey, appVersionCode, androidApi, abi)
                            expectedMedia?.let { SourceCatalogOrigin(installed.installation.baseUrl, installed.artifacts.source).requireOwned(it) }
                            val values = settings(installed.installation)
                            check(expectedConfiguration == null || configuration(values) == expectedConfiguration) { "Source request configuration changed" }
                            val binding = Binding(installed.installation, installed.authoritySha256, configuration(values))
                            if (entry.binding != binding) {
                                entry.session?.close()
                                entry.session = null
                                val sourceHost = host(installed.artifacts.source)
                                try {
                                    entry.session = QuickJsSourceSession(installed.artifacts.source, installed.artifacts.codeBytes(), bootstrap(), values, sourceHost)
                                } catch (failure: Throwable) { sourceHost.close(); throw failure }
                                entry.binding = binding
                            }
                            // A settings/approval change during preparation cannot start stale source code.
                            check(request.key.first == profileId() && isEnabled(ownerKey)
                                && registry.installedAuthority(ownerKey) == binding.authority
                                && configuration(settings(installed.installation)) == binding.configuration) { "Source changed during preparation" }
                            ensureActive()
                            if (background && playing.value) throw SourceWorkCancelled()
                            val value = requireNotNull(entry.session).call(method, arguments, timeoutMillis)
                            val result = SourceCallResult(installed.installation, installed.artifacts.source, request.key.first,
                                installed.authoritySha256, binding.configuration, value)
                            requireCurrent(result)
                            ensureActive()
                            result
                        }
                    }
                } finally { release(request) }
            }
        }

    suspend fun cancelRoute(route: String) {
        mutex.withLock { requests.values.filter { it.route == route }.forEach { it.job.cancel(SourceWorkCancelled()) } }
    }

    suspend fun close() = withContext(NonCancellable) {
        val jobs = mutex.withLock {
            closed = true
            requests.keys.toList().also { list -> list.forEach { it.cancel(SourceWorkCancelled()) }; signal() }
        }
        jobs.joinAll()
        scope.coroutineContext.job.cancelAndJoin()
    }

    private fun configuration(value: JsonObject): String = extensionSha256(extensionCanonical(value).also {
        extensionJson(it, 32768)
    })

    private fun signal() {
        _foregroundBusy.value = requests.values.any { !it.background && it.job.isActive }
        changed.value += 1
    }

    private suspend fun acquire(request: Request): Entry {
        while (true) {
            currentCoroutineContext().ensureActive()
            var granted: Entry? = null
            val version = mutex.withLock {
                check(!closed) { "Source controller is closed" }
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
