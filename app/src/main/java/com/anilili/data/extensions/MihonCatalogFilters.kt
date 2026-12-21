package com.anilili.data.extensions

import eu.kanade.tachiyomi.source.Source
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Native filter instances retain their original SDK execution until actual cleanup has joined. */
internal class MihonCatalogFilters private constructor(private val installed: NativeInstalledPackage,
    private val lease: MihonSourceSessions.Lease, private val executionGeneration: String,
    model: MihonFilterModel) : SourceCatalogFilters {
    private val lock = Any()
    private var original: MihonFilterModel? = model
    private var authority: SourceResourceAuthority? = null
    private var verify: (suspend () -> Unit)? = null
    private var released: (() -> Unit)? = null
    private var cleanupFailure: Throwable? = null
    private val jobs = mutableSetOf<Job>()
    override val generation = UUID.randomUUID().toString()
    override val schema = model.schema
    override val searchWithFiltersSupported = true // Source.getSearchManga explicitly takes both arguments
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { withContext(NonCancellable) {
            try { lease.close() } catch (failure: Throwable) { synchronized(lock) { cleanupFailure = failure } }
        } }
    }.also { it.invokeOnCompletion {
        val callback = synchronized(lock) { released.also { released = null; verify = null } }
        try { callback?.invoke() } finally { scope.cancel() }
    } }

    fun belongsTo(other: NativeInstalledPackage) = installed.profileId == other.profileId
        && installed.installation == other.installation && installed.authoritySha256 == other.authoritySha256
        && installed.configurationRevision == other.configurationRevision && other.source.engine == "mihon"
    override fun bind(owner: SourceResourceAuthority, verifyCurrent: suspend () -> Unit, onClose: () -> Unit) = synchronized(lock) {
        check(original != null && authority == null && lease.current && owner.profileId == installed.profileId
            && owner.installation == installed.installation && owner.authoritySha256 == installed.authoritySha256)
        authority = owner; verify = verifyCurrent; released = onClose
    }
    override fun resources(): SourceResourceAuthority = synchronized(lock) { check(original != null); requireNotNull(authority) }
    override suspend fun validate() {
        val callback = synchronized(lock) { check(original != null && lease.current); requireNotNull(verify) }
        callback(); currentCoroutineContext().ensureActive()
        synchronized(lock) { check(original != null && lease.current) }
    }
    override fun select(values: JsonObject, query: String): SourceCatalogFilterSelection {
        require(query.length <= 512)
        val copy = extensionJson(extensionCanonical(values), 64 * 1024)
        synchronized(lock) { check(lease.current); requireNotNull(authority); requireNotNull(original).validate(copy) }
        return SourceCatalogFilterSelection(this, copy)
    }

    suspend fun search(selection: SourceCatalogFilterSelection, query: String, page: Int, before: suspend () -> Unit): JsonElement = coroutineScope {
        require(selection.snapshot === this@MihonCatalogFilters && query.length <= 512 && page in 1..10_000)
        val job = currentCoroutineContext().job
        val model = synchronized(lock) { requireNotNull(original).also { jobs.add(job) } }
        try {
            validate(); before()
            lease.execute({ validate(); before() }) { execution ->
                check(execution.id == executionGeneration) { "Source filter execution changed" }
                execution.loaded.withSource(installed.source) { api ->
                    model.withValues(selection.values) { filters -> mihonFilteredSearch(api, installed.source, query, page, filters) }
                }
            }.also { validate(); before() }
        } finally { synchronized(lock) { jobs.remove(job) } }
    }

    override fun close() {
        val active = synchronized(lock) {
            if (original == null) return
            original = null; verify = null; jobs.toList()
        }
        active.forEach { it.cancel(SourceWorkCancelled()) }; cleanup.cancel()
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        close(); synchronized(lock) { jobs.toList() }.joinAll(); cleanup.join()
        synchronized(lock) { cleanupFailure }?.let { throw it }
    }
    override fun toString() = "OwnedMihonCatalogueFilters"
    companion object {
        fun load(installed: NativeInstalledPackage, lease: MihonSourceSessions.Lease,
            executionGeneration: String, api: Source): MihonCatalogFilters {
            val selector = requireNotNull(installed.source.selector as? NativeMihonSelector)
            require(installed.source.engine == "mihon" && lease.current && api.id.toString() == selector.declaredId
                && api.name == selector.name && api.lang == selector.language)
            return MihonCatalogFilters(installed, lease, executionGeneration, MihonFilterModel(api.getFilterList()))
        }
    }
}
