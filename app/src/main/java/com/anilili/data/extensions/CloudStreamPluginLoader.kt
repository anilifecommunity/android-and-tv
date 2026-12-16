@file:OptIn(com.lagradost.cloudstream3.InternalAPI::class, com.lagradost.cloudstream3.Prerelease::class)

package com.anilili.data.extensions

import android.content.Context
import android.app.Activity
import android.content.res.Resources
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.PluginBrowserFactory
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.AtomicList
import dalvik.system.DexClassLoader
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonArray
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * A call-scoped trusted-code host, not installation or publisher approval. Production callers
 * must provide encrypted profile/package context and a current registry/consent check. Nothing
 * invokes this host from startup or inventory. Native code retains application permissions.
 */
internal class CloudStreamPluginLoader(
    private val files: NativeExtensionFiles,
    context: Context,
    private val classLoader: ((File, ClassLoader) -> ClassLoader)? = null,
    private val resources: (Context, File) -> Resources = { owner, archive ->
        @Suppress("DEPRECATION")
        val info = requireNotNull(owner.packageManager.getPackageArchiveInfo(archive.path, 0)?.applicationInfo) {
            "Native package resources are unavailable"
        }
        info.sourceDir = archive.path; info.publicSourceDir = archive.path
        owner.packageManager.getResourcesForApplication(info)
    },
    private val recovery: NativeRuntimeRecovery = NativeRuntimeRecovery(context),
) {
    internal class Loaded internal constructor(private val providers: List<MainAPI>, private val settings: Boolean,
        private val requireOwned: () -> Unit, private val settingsAction: suspend (Activity) -> Unit) {
        fun describe(code: NativePackageCode, discriminators: Map<String, String> = emptyMap()): List<NativeSourceDescription> =
            requireOwned().let { describeCloudStreamSources(code, providers, settings, discriminators) }
        fun discover(code: NativePackageCode): NativeDiscoveryDraft = requireOwned().let { discoverCloudStreamSources(code, providers, settings) }
        suspend fun openSettings(activity: Activity) { requireOwned(); settingsAction(activity); requireOwned() }
        fun settingsBrowserUrl(source: NativeSourceDescription): String? = requireOwned().let {
            providers.singleOrNull { it.javaClass.name == source.selector.className && it.name == source.selector.name
                && extensionSha256(it.mainUrl.toByteArray(Charsets.UTF_8)) == source.selector.mainUrlSha256 }?.mainUrl
        }
        suspend fun video(source: NativeSourceDescription, arguments: JsonArray) = cloudStreamVideo(provider(source), arguments)
        suspend fun observeVideo(source: NativeSourceDescription, arguments: JsonArray, update: suspend (List<SourceVideoSource>) -> Unit) =
            cloudStreamVideos(provider(source), arguments).collect { update(it) }
        suspend fun call(source: NativeSourceDescription, method: SourceMethod, arguments: JsonArray) = cloudStreamCall(
            provider(source), source, method, arguments)
        private fun provider(source: NativeSourceDescription) = requireOwned().let { requireNotNull(providers.singleOrNull { provider -> provider.javaClass.name == source.selector.className && provider.name == source.selector.name
                && extensionSha256(provider.mainUrl.toByteArray(Charsets.UTF_8)) == source.selector.mainUrlSha256 }) {
                "The approved native source binding changed; rediscovery is required"
            } }
        /** Bundle identity plus all selector fields must match; never fall back to another name. */
        fun source(className: String, name: String, mainUrl: String): MainAPI = requireOwned().let { requireNotNull(providers.singleOrNull {
            it.javaClass.name == className && it.name == name && it.mainUrl == mainUrl
        }) { "The reviewed native source is unavailable or ambiguous" } }
        override fun toString(): String = "LoadedCloudStreamPlugin"
    }

    suspend fun <T> withPlugin(archive: CloudStreamArchive, packageOwner: String, sourceContext: Context,
        requireCurrent: suspend () -> Unit, network: OkHttpClient? = null, dedicatedSettings: Boolean = false,
        browser: PluginBrowserFactory? = null, action: suspend (Loaded) -> T): T {
        require(!dedicatedSettings || network != null) { "Native settings need their owned network" }
        require(browser == null || network != null) { "Native browser needs its owned network" }
        val invoke: suspend () -> T = {
            withContext(Dispatchers.IO) {
                require(EXTENSION_HASH.matches(packageOwner))
                requireCurrent()
                val codeLease = files.pin(archive.artifact)
                try {
                    val file = codeLease.file
                    requireCurrent(); currentCoroutineContext().ensureActive()
                    val load = if (classLoader == null) recovery.begin(packageOwner, archive.artifact) else null
                    val loader = try {
                        requireCurrent(); currentCoroutineContext().ensureActive()
                        val parent = requireNotNull(Plugin::class.java.classLoader)
                        classLoader?.invoke(file, parent)
                            ?: DexClassLoader(file.path, requireNotNull(load).optimizedDirectory.path, null, parent)
                    } catch (failure: Throwable) {
                        try { load?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                        throw failure
                    }
                    val token = "$packageOwner:${UUID.randomUUID()}"
                    // The SDK registry is process-global; its host mutex serializes every managed load.
                    // Constructors can register SDK-owned classes before filename is assigned, and can
                    // even register the same existing object twice. Classloader/equality filters miss it.
                    val before = APIHolder.allProviders.withLock { APIHolder.allProviders.toList() }
                    val beforeMapped = APIHolder.apis.withLock { APIHolder.apis.toList() }
                    val beforeMap = APIHolder.apiMap?.toMap()
                    val beforeExtractors = extractorApis.withLock { extractorApis.toList() }
                    val providerOwners = (before + beforeMapped).map { it to it.sourcePlugin }
                    val extractorOwners = beforeExtractors.map { it to it.sourcePlugin }
                    var instance: BasePlugin? = null
                    var registrations: Closeable? = null
                    val owned = AtomicBoolean(true)
                    var failure: Throwable? = null
                    try {
                        registrations = CloudStreamApp.bindPluginRegistrations(loader, token)
                        val type = loader.loadClass(archive.pluginClassName)
                        require(type.classLoader === loader && BasePlugin::class.java.isAssignableFrom(type)) { "Native plugin class differs from the reviewed archive" }
                        requireCurrent(); currentCoroutineContext().ensureActive()
                        val pluginInstance = type.getDeclaredConstructor().newInstance() as BasePlugin
                        instance = pluginInstance
                        pluginInstance.filename = token
                        if (archive.requiresResources) {
                            val plugin = requireNotNull(pluginInstance as? Plugin) { "Native plugin cannot receive its resources" }
                            plugin.resources = resources(sourceContext, file)
                        }
                        requireCurrent(); currentCoroutineContext().ensureActive()
                        if (pluginInstance is Plugin) pluginInstance.load(sourceContext) else pluginInstance.load()
                        requireCurrent(); currentCoroutineContext().ensureActive()
                        val providers = APIHolder.allProviders.withLock { APIHolder.allProviders.filter { it.sourcePlugin == token }.toList() }
                        require(providers.size <= 128 && extractorApis.withLock { extractorApis.count { it.sourcePlugin == token } } <= 256) { "Native registration limit" }
                        val loaded = Loaded(providers, (pluginInstance as? Plugin)?.openSettings != null,
                            requireOwned = { check(owned.get()) { "Native plugin scope has ended" } }, settingsAction = { activity ->
                                requireCurrent()
                                withContext(Dispatchers.Main.immediate) {
                                    check(owned.get()); requireCurrent()
                                    requireNotNull((pluginInstance as? Plugin)?.openSettings) { "This source has no native settings" }.invoke(activity)
                                    requireCurrent()
                                }
                            })
                        action(loaded).also { requireCurrent(); currentCoroutineContext().ensureActive() }
                    } catch (error: Throwable) { failure = error; throw error }
                    finally {
                        owned.set(false)
                        withContext(NonCancellable) {
                            try { instance?.beforeUnload() }
                            catch (cleanup: Throwable) { failure?.addSuppressed(cleanup) ?: throw cleanup }
                            finally {
                                try {
                                    // Retire and drain SDK mutations BEFORE restoring the snapshot.
                                    registrations?.close()
                                } finally {
                                    try {
                                        providerOwners.forEach { (provider, owner) -> provider.sourcePlugin = owner }
                                        extractorOwners.forEach { (extractor, owner) -> extractor.sourcePlugin = owner }
                                        APIHolder.allProviders.withLock { APIHolder.allProviders.clear(); APIHolder.allProviders.addAll(before) }
                                        APIHolder.apis = AtomicList(beforeMapped)
                                        APIHolder.apiMap = beforeMap
                                        extractorApis.withLock { extractorApis.clear(); extractorApis.addAll(beforeExtractors) }
                                    } finally { try { (loader as? Closeable)?.close() } finally { load?.close() } }
                                }
                            }
                        }
                    }
                } finally { codeLease.close() }
            }
        }
        return if (dedicatedSettings && browser != null) CloudStreamApp.withSettingsPluginBrowserNetwork(sourceContext, requireNotNull(network), browser, invoke)
            else if (dedicatedSettings) CloudStreamApp.withSettingsPluginNetwork(sourceContext, requireNotNull(network), invoke)
            else if (network == null) CloudStreamApp.withPluginContext(sourceContext, invoke)
            else if (browser != null) CloudStreamApp.withPluginBrowserNetwork(sourceContext, network, browser, invoke)
            else CloudStreamApp.withPluginNetwork(sourceContext, network, invoke)
    }
}
