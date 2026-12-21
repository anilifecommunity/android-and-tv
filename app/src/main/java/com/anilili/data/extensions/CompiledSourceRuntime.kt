package com.anilili.data.extensions

import com.anilili.data.settings.CompiledSourceChoice
import com.anilili.data.settings.CompiledSourceChoices
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.koitharu.kotatsu.parsers.network.UserAgents

private fun compiledInstallation(source: KotatsuSourceDescription, choice: CompiledSourceChoice) =
    InstalledExtensionSource(source.ownerKey, KOTATSU_SOURCE_ORIGIN, source.identity,
        source.name, source.version, source.versionCode,
        extensionSha256(extensionCanonical(buildJsonArray { add("compiled-source-entry-v1"); add(source.sourceId); add(KOTATSU_BINARY_SHA256) })),
        choice.lifecycle, choice.installed, null)

/** A bundled source is its own backend; it is never an unsigned native APK or signed JS package. */
internal class CompiledInstalledSource(val profileId: String, val source: KotatsuSourceDescription,
    choice: CompiledSourceChoice, val configurationRevision: Long) {
    val installation = compiledInstallation(source, choice)
    val authoritySha256 = extensionSha256(extensionCanonical(buildJsonArray {
        add("compiled-source-authority-v1"); add(profileId); add(source.ownerKey); add(installation.entrySha256); add(choice.lifecycle)
    }))
    init { require(choice.installed && configurationRevision in 0..MAX_EXTENSION_INTEGER) }
    override fun toString() = "CompiledInstalledSource"
}

internal class CompiledSourceRuntime(private val preferences: NativeSourcePreferences,
    inventory: () -> KotatsuBundledInventory,
    private val choices: suspend (String) -> CompiledSourceChoices,
    private val profileId: () -> String,
    private val conservativeMemory: Boolean,
    private val catalogueFactory: () -> KotatsuCompiledCatalog = KotatsuCompiledCatalog::load,
    private val userAgent: () -> String = { UserAgents.FIREFOX_MOBILE },
    private val parserFactory: (KotatsuLoaderContext, ParserMangaSource) -> MangaParser = { context, source -> context.newParserInstance(source) },
) {
    private val metadata by lazy(inventory)
    private val descriptions by lazy { metadata.sources.filter { it.contentType != "NOVEL" }
        .associate { it.ownerKey to KotatsuSourceDescription(it, metadata.version, metadata.revision) } }
    private val catalogueLock = Mutex()
    private var catalogue: KotatsuCompiledCatalog? = null
    val configurationChanges get() = preferences.configurationChanges

    suspend fun installedSources(profile: String): List<InstalledExtensionSource> = withContext(Dispatchers.IO) {
        check(profile == profileId()) { "Compiled source profile changed" }
        val decisions = choices(profile)
        val sources = descriptions.values.filter { !it.metadata.broken && decisions.choice(it.ownerKey).installed }.map { source ->
            // Inventory reads no private source settings and constructs no parser/context.
            compiledInstallation(source, decisions.choice(source.ownerKey))
        }
        check(profile == profileId()) { "Compiled source profile changed" }
        sources
    }

    suspend fun load(profile: String, owner: String): CompiledInstalledSource? = withContext(Dispatchers.IO) {
        check(profile == profileId()) { "Compiled source profile changed" }
        val source = descriptions[owner] ?: return@withContext null
        check(!source.metadata.broken) { "This source is marked unavailable in the bundled catalogue" }
        val choice = choices(profile).choice(owner)
        check(choice.installed) { "This bundled source was removed" }
        val result = CompiledInstalledSource(profile, source, choice, preferences.configuration(profile, owner))
        check(profile == profileId()) { "Compiled source profile changed" }
        result
    }

    suspend fun configuration(profile: String, owner: String): JsonObject {
        val installed = requireNotNull(load(profile, owner)) { "Compiled source is unavailable" }
        return buildJsonObject { put("compiledConfigurationRevision", installed.configurationRevision) }
    }

    private suspend fun current(expected: CompiledInstalledSource) {
        val actual = requireNotNull(load(expected.profileId, expected.installation.ownerKey))
        check(actual.authoritySha256 == expected.authoritySha256 && actual.configurationRevision == expected.configurationRevision) {
            "Compiled source installation or configuration changed"
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun compiledCatalogue(): KotatsuCompiledCatalog = catalogueLock.withLock {
        catalogue ?: catalogueFactory().also {
            check(it.version == metadata.version && it.revision == metadata.revision
                && extensionSha256(it.inventoryReceipt().toString().toByteArray(Charsets.UTF_8)) == KOTATSU_INVENTORY_SHA256) {
                "Compiled source bundle differs from its qualified inventory"
            }
            catalogue = it
        }
    }

    fun prepare(installed: CompiledInstalledSource): SourceSession = Session(installed)

    private inner class Session(private val installed: CompiledInstalledSource) : SourceSession {
        private val lock = Any()
        private var closed = false
        private val work = mutableMapOf<Job, NativeSourcePreferences.NativePreferenceContext?>()
        override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement = coroutineScope {
            require(timeoutMillis in 1..60_000 && extensionCanonical(arguments).size <= 1024 * 1024)
            method.capability?.let { require(it in installed.source.capabilities) }
            val job = currentCoroutineContext().job
            synchronized(lock) { check(!closed && job !in work); work[job] = null }
            var owner: NativeSourcePreferences.NativePreferenceContext? = null
            var context: KotatsuLoaderContext? = null
            try { withTimeout(timeoutMillis.toLong()) {
                current(installed)
                val privateOwner = preferences.open(installed.profileId, installed.source.ownerKey).also { owner = it }
                synchronized(lock) { check(!closed); work[job] = privateOwner }
                check(privateOwner.stamp().configurationRevision == installed.configurationRevision)
                val compiled = compiledCatalogue()
                val source = compiled.source(installed.source.metadata.originalName)
                val privateContext = KotatsuLoaderContext(privateOwner, source, compiled.bundleForHost(), userAgent(), conservativeMemory).also { context = it }
                val parser = parserFactory(privateContext, source)
                current(installed); privateContext.requireCurrent()
                val result = kotatsuCall(parser, installed.source, method, arguments)
                require(extensionCanonical(result).size <= 4 * 1024 * 1024) { "Compiled source result limit" }
                current(installed); privateContext.requireCurrent()
                result
            } } catch (_: NotImplementedError) { throw SourceMethodUnavailable(method) }
            catch (_: LinkageError) { throw IllegalStateException("This Comics source requires a supported runtime on this device") }
            finally { withContext(NonCancellable) {
                try { context?.closeAndJoin() } finally { try { owner?.close() } finally { synchronized(lock) { work.remove(job) } } }
            } }
        }
        override suspend fun close(): Unit = withContext(NonCancellable) {
            val active = synchronized(lock) { closed = true; work.toMap() }
            active.keys.forEach { it.cancel(SourceWorkCancelled()) }
            var failure: Throwable? = null
            try { active.values.filterNotNull().forEach {
                try { it.close() } catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup) }
            } } finally { active.keys.joinAll() }
            failure?.let { throw it }
            Unit
        }
    }
}
