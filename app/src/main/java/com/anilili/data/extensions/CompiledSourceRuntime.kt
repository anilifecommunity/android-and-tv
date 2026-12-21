package com.anilili.data.extensions

import com.anilili.data.settings.CompiledSourceChoice
import com.anilili.data.settings.CompiledSourceChoices
import com.lagradost.cloudstream3.PluginBrowserFactory
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.HttpUrl
import okhttp3.Headers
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

/** Public inventory plus original-profile decision; no private configuration or SDK context. */
internal class CompiledSourceInventory(val profileId: String, val source: KotatsuSourceDescription, val choice: CompiledSourceChoice) {
    val installation = if (choice.installed && !source.metadata.broken) compiledInstallation(source, choice) else null
    override fun toString() = "CompiledSourceInventory"
}

internal class CompiledSourceRuntime(private val preferences: NativeSourcePreferences,
    inventory: () -> KotatsuBundledInventory,
    private val choices: suspend (String) -> CompiledSourceChoices,
    private val profileId: () -> String,
    private val conservativeMemory: Boolean,
    private val catalogueFactory: () -> KotatsuCompiledCatalog = KotatsuCompiledCatalog::load,
    private val userAgent: () -> String = { UserAgents.FIREFOX_MOBILE },
    private val parserFactory: (KotatsuLoaderContext, ParserMangaSource) -> MangaParser = { context, source -> context.newParserInstance(source) },
    private val browserFactory: (NativeSourcePreferences.NativePreferenceContext) -> PluginBrowserFactory? = { null },
) {
    private val metadata by lazy(inventory)
    private val descriptions by lazy { metadata.sources.filter { it.contentType != "NOVEL" }
        .associate { it.ownerKey to KotatsuSourceDescription(it, metadata.version, metadata.revision) } }
    private val catalogueLock = Mutex()
    private var catalogue: KotatsuCompiledCatalog? = null
    val configurationChanges get() = preferences.configurationChanges

    suspend fun inventory(profile: String): List<CompiledSourceInventory> = withContext(Dispatchers.IO) {
        check(profile == profileId()) { "Compiled source profile changed" }
        val decisions = choices(profile)
        val sources = descriptions.values.map { source ->
            // Inventory reads no private source settings and constructs no parser/context.
            CompiledSourceInventory(profile, source, decisions.choice(source.ownerKey))
        }
        check(profile == profileId()) { "Compiled source profile changed" }
        sources
    }

    suspend fun installedSources(profile: String): List<InstalledExtensionSource> = inventory(profile).mapNotNull { it.installation }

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

    suspend fun openBrowser(installed: CompiledInstalledSource, register: suspend (CompiledSourceBrowserVisit) -> Unit,
        startUrl: HttpUrl? = null,
        release: suspend () -> Unit): CompiledSourceBrowserVisit {
        var owner: NativeSourcePreferences.NativePreferenceContext? = null
        var context: KotatsuLoaderContext? = null
        var pending: CompiledSourceBrowserVisit? = null
        try { return withContext(Dispatchers.IO) { withTimeout(15_000) {
            current(installed)
            val privateOwner = preferences.open(installed.profileId, installed.source.ownerKey).also { owner = it }
            check(privateOwner.stamp().configurationRevision == installed.configurationRevision)
            val compiled = compiledCatalogue(); val source = compiled.source(installed.source.metadata.originalName)
            val agent = userAgent()
            val factory = requireNotNull(browserFactory(privateOwner)) { "Private source browser unavailable" }
            val privateContext = KotatsuLoaderContext(privateOwner, source, compiled.bundleForHost(), agent, conservativeMemory,
                factory).also { context = it }
            val parser = parserFactory(privateContext, source).also { privateContext.bindParser(it) }
            val domain = (parser.domain.toHttpUrlOrNull() ?: "https://${parser.domain}".toHttpUrl()).also(::requireSourceUrl)
            val address = (startUrl ?: domain).also(::requireSourceUrl)
            val headers = parser.getRequestHeaders()
            // A separate sign-in origin must not inherit source API authorization/explicit Cookie headers.
            val initialHeaders = if (address.host == domain.host && address.port == domain.port) headers
                else Headers.Builder().add("User-Agent", headers["User-Agent"] ?: agent).build()
            val request = Request.Builder().url(address).headers(initialHeaders).get().build()
            privateContext.closeAndJoin(); context = null // no parser/script/network held during human interaction
            current(installed); privateOwner.requireCurrent()
            val visit = CompiledSourceBrowserVisit(installed, privateOwner, factory, request, headers["User-Agent"] ?: agent,
                release).also { pending = it }
            register(visit); visit.open()
            current(installed); currentCoroutineContext().ensureActive()
            visit
        } } } catch (failure: Throwable) {
            withContext(NonCancellable) {
                val visit = pending
                if (visit != null) visit.closeAndJoin()
                else try { context?.closeAndJoin() } finally { try { owner?.close() } finally { release() } }
            }
            throw failure
        }
    }

    /** Caller holds the existing controller settings admission; only the selected parser is read. */
    suspend fun openSettings(installed: CompiledInstalledSource,
        transaction: suspend (suspend () -> Unit) -> Unit, release: suspend () -> Unit): CompiledSourceSettingsVisit {
        var owner: NativeSourcePreferences.NativePreferenceContext? = null
        var context: KotatsuLoaderContext? = null
        var pending: CompiledSourceSettingsVisit? = null
        try { return withContext(Dispatchers.IO) { withTimeout(15_000) {
            current(installed)
            val privateOwner = preferences.open(installed.profileId, installed.source.ownerKey, NativePreferencePurpose.USER_SETTINGS).also { owner = it }
            check(privateOwner.stamp().configurationRevision == installed.configurationRevision)
            val compiled = compiledCatalogue()
            val source = compiled.source(installed.source.metadata.originalName)
            val privateContext = KotatsuLoaderContext(privateOwner, source, compiled.bundleForHost(), userAgent(), conservativeMemory,
                browserFactory(privateOwner)).also { context = it }
            val parser = parserFactory(privateContext, source).also { privateContext.bindParser(it) }
            val keys = mutableListOf<org.koitharu.kotatsu.parsers.config.ConfigKey<*>>()
            parser.onCreateConfig(keys)
            current(installed); privateContext.requireCurrent()
            // The supplied existing install-choice transaction owns lifecycle/profile admission.
            // Do not re-enter its DataStore edit from an installation lookup during that batch.
            val visit = CompiledSourceSettingsVisit(privateOwner, source.name, keys,
                { preferences.requireActiveProfile(installed.profileId) }, transaction, release).also { pending = it }
            // Editing needs only the encrypted owner, never a live parser/script/network context.
            privateContext.closeAndJoin(); context = null
            currentCoroutineContext().ensureActive()
            visit
        } } } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { context?.closeAndJoin() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                try { pending?.closeAndJoin() ?: owner?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            }
            if (failure is NotImplementedError) throw SourceMethodUnavailable(SourceMethod.SETTINGS)
            throw failure
        }
    }

    private class OwnedCall(var context: NativeSourcePreferences.NativePreferenceContext? = null,
        var lease: KotatsuSourceExecution.Lease? = null)

    private inner class Session(private val installed: CompiledInstalledSource) : SourceSession {
        private val lock = Any()
        private var closed = false
        private val work = mutableMapOf<Job, OwnedCall>()
        override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement =
            execute(method, arguments, timeoutMillis) { execution, _ ->
                kotatsuCall(execution.parser, installed.source, method, arguments)
                    .also { require(extensionCanonical(it).size <= 4 * 1024 * 1024) { "Compiled source result limit" } }
            }

        override suspend fun invoke(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): SourceInvocation {
            if (method == SourceMethod.FILTERS) {
                var pending: KotatsuCatalogFilters? = null
                try { return execute(method, arguments, timeoutMillis) { execution, _ ->
                    KotatsuCatalogFilters.load(installed, execution.parser).also { pending = it }
                }.let { SourceInvocation.Filters(it) } }
                catch (failure: Throwable) { pending?.close(); throw failure }
            }
            if (method !in setOf(SourceMethod.PAGES, SourceMethod.ARTWORK)) return SourceInvocation.Json(call(method, arguments, timeoutMillis))
            var pending: KotatsuImageChapter? = null
            try {
                return execute(method, arguments, timeoutMillis) { execution, root ->
                    val source = execution.parser.source
                    if (method == SourceMethod.PAGES) {
                        val chapter = KotatsuModelCodec.chapter(source, arguments[0].extensionString(8192))
                        val pages = execution.parser.getPages(chapter)
                        val retained = root.retain()
                        try { KotatsuImageChapter.pages(installed, retained, source, chapter, pages).also { pending = it } }
                        catch (failure: Throwable) { retained.closeAndJoin(); throw failure }
                    } else {
                        require(arguments.size == 1)
                        val image = decodeSourcePages(arguments).single()
                        val retained = root.retain()
                        try { KotatsuImageChapter.artwork(installed, retained, image).also { pending = it } }
                        catch (failure: Throwable) { retained.closeAndJoin(); throw failure }
                    }
                }.let { SourceInvocation.NativeImages(it) }
            } catch (failure: Throwable) { withContext(NonCancellable) { pending?.closeAndJoin() }; throw failure }
        }

        override suspend fun invokeFiltered(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int,
            filters: SourceCatalogFilterSelection?): SourceInvocation {
            if (filters == null) return invoke(method, arguments, timeoutMillis)
            require(method in setOf(SourceMethod.SEARCH, SourceMethod.POPULAR) && (filters.snapshot as? KotatsuCatalogFilters)?.belongsTo(installed) == true)
            filters.snapshot.validate()
            return execute(method, arguments, timeoutMillis) { execution, _ ->
                SourceInvocation.Json(kotatsuCall(execution.parser, installed.source, method, arguments, filters)
                    .also { require(extensionCanonical(it).size <= 4 * 1024 * 1024) })
            }.also { filters.snapshot.validate() }
        }

        private suspend fun <T> execute(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int,
            action: suspend (KotatsuSourceExecution, KotatsuSourceExecution.Lease) -> T): T = coroutineScope {
            require(timeoutMillis in 1..60_000 && extensionCanonical(arguments).size <= 1024 * 1024)
            method.capability?.let { require(it in installed.source.capabilities) }
            val job = currentCoroutineContext().job
            val owned = OwnedCall()
            synchronized(lock) { check(!closed && job !in work); work[job] = owned }
            var context: KotatsuLoaderContext? = null
            try { withTimeout(timeoutMillis.toLong()) {
                current(installed)
                val privateOwner = preferences.open(installed.profileId, installed.source.ownerKey)
                synchronized(lock) { owned.context = privateOwner; check(!closed) }
                check(privateOwner.stamp().configurationRevision == installed.configurationRevision)
                val compiled = compiledCatalogue()
                val source = compiled.source(installed.source.metadata.originalName)
                val privateContext = KotatsuLoaderContext(privateOwner, source, compiled.bundleForHost(), userAgent(), conservativeMemory,
                    browserFactory(privateOwner)).also { context = it }
                val parser = parserFactory(privateContext, source).also { privateContext.bindParser(it) }
                current(installed); privateContext.requireCurrent()
                val execution = KotatsuSourceExecution(privateOwner, privateContext, parser) { current(installed) }
                val root = execution.acquire()
                synchronized(lock) { owned.lease = root; check(!closed) }
                root.execute { action(it, root) }
            } } catch (_: NotImplementedError) { throw SourceMethodUnavailable(method) }
            catch (_: LinkageError) { throw IllegalStateException("This Comics source requires a supported runtime on this device") }
            finally { withContext(NonCancellable) {
                try {
                    val root = owned.lease
                    if (root != null) root.closeAndJoin()
                    else try { context?.closeAndJoin() } finally { owned.context?.close() }
                } finally { synchronized(lock) { work.remove(job) } }
            } }
        }
        override suspend fun close(): Unit = withContext(NonCancellable) {
            val active = synchronized(lock) { closed = true; work.toMap() }
            active.keys.forEach { it.cancel(SourceWorkCancelled()) }
            var failure: Throwable? = null
            try { active.values.forEach {
                try { it.lease?.close() ?: it.context?.close() }
                catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup) }
            } } finally { active.keys.joinAll() }
            failure?.let { throw it }
            Unit
        }
    }
}
