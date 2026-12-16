package com.anilili.data.extensions

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow

/** Native dispatch reuses the registry, private owner and controller; preparation does not load code. */
internal class NativeSourceRuntime(private val packages: NativePackageStore, private val preferences: NativeSourcePreferences,
    private val files: NativeExtensionFiles, private val loader: CloudStreamPluginLoader) {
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

    suspend fun playback(authority: SourceResourceAuthority): NativePlaybackContext? {
        val installed = load(authority.profileId, authority.installation.ownerKey) ?: return null
        check(installed.authoritySha256 == authority.authoritySha256) { "Native playback approval changed" }
        val context = preferences.open(installed.profileId, installed.source.packageKey)
        try {
            check(context.stamp().configurationRevision == installed.configurationRevision)
            check(load(installed.profileId, installed.installation.ownerKey)?.authoritySha256 == installed.authoritySha256)
            currentCoroutineContext().ensureActive()
            return NativePlaybackContext(context)
        } catch (failure: Throwable) {
            try { context.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private inner class NativeSession(private val installed: NativeInstalledPackage) : SourceSession {
        private val lock = Any()
        private var closed = false
        private val work = mutableMapOf<Job, NativeSourcePreferences.NativePreferenceContext?>()
        private suspend fun current() {
            synchronized(lock) { check(!closed) { "Native source session ended" } }
            val actual = requireNotNull(load(installed.profileId, installed.installation.ownerKey))
            check(actual.authoritySha256 == installed.authoritySha256) { "Native source installation changed" }
            currentCoroutineContext().ensureActive()
        }
        override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement =
            invokeOwned(method, arguments, timeoutMillis) { loaded ->
                loaded.call(installed.source, method, arguments).also { require(extensionCanonical(it).size <= 4 * 1024 * 1024) }
            }

        override suspend fun invoke(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): SourceInvocation =
            if (method == SourceMethod.STREAMS) invokeOwned(method, arguments, timeoutMillis) { loaded ->
                SourceInvocation.NativeVideo(loaded.video(installed.source, arguments))
            } else SourceInvocation.Json(call(method, arguments, timeoutMillis))

        override fun observeVideo(arguments: JsonArray, timeoutMillis: Int): Flow<SourceInvocation> = channelFlow {
            invokeOwned(SourceMethod.STREAMS, arguments, timeoutMillis) { loaded ->
                loaded.observeVideo(installed.source, arguments) { send(SourceInvocation.NativeVideo(it)) }
            }
        }.buffer(Channel.CONFLATED)

        private suspend fun <T> invokeOwned(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int,
            action: suspend (CloudStreamPluginLoader.Loaded) -> T): T = coroutineScope {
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
                    val archive = CloudStreamArchive.inspect(files, code.artifact, code.entryClass, code.nativeVersion)
                    require(archive.requiresResources == code.requiresResources)
                    NativeSourceNetwork(privateContext).use { network ->
                        loader.withPlugin(archive, code.packageKey, privateContext, requireCurrent = {
                            privateContext.requireCurrent(); current()
                        }, network = network.client, browser = NativeSourceBrowserFactory(privateContext)) { loaded ->
                            action(loaded)
                        }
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
            finally { active.keys.joinAll() }
            failure?.let { throw it }
            Unit
        }
    }
}
