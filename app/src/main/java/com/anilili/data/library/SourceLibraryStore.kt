package com.anilili.data.library

import android.content.Context
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.extensions.*
import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.settings.ContentSelection
import com.anilili.data.storage.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import kotlinx.serialization.json.*
import java.util.Collections

internal val SOURCE_LIBRARY_STATUSES = listOf("CURRENT", "PLANNING", "COMPLETED", "PAUSED", "DROPPED", "REPEATING")
internal data class SourceLibraryEntry(val ref: MediaRef, val title: String, val status: String?, val isAdult: Boolean?, val saved: Boolean,
    val unitId: String?, val watchedAt: Long?, val groupIndex: Int? = null)
internal class SourceLibraryPage(val entries: List<SourceLibraryEntry>, val nextOffset: Int?)
internal class SavedSourceItem(val ownerKey: String, val item: SourceMediaItem, val unitId: String?)
internal data class SourceLibraryFilter(val kind: MediaKind? = null, val query: String = "", val status: String? = null,
    val hideAdult: Boolean = true, val history: Boolean = false, val selection: ContentSelection? = null) {
    init { require(query.length <= 256 && (status == null || status in SOURCE_LIBRARY_STATUSES)) }
}
internal fun SourceList.supports(filter: SourceLibraryFilter) = supports(filter.kind) &&
    (filter.selection == null || kinds == null || kinds.any { it in filter.selection.kinds })
internal class StaleLibraryCounts : IllegalStateException("The library changed while counting")
internal class SourceLibraryCounts(val revision: Long, val filter: SourceLibraryFilter,
    matching: Map<String, Long>, totals: Map<String, Long>) {
    val matching: Map<String, Long> = Collections.unmodifiableMap(matching)
    val totals: Map<String, Long> = Collections.unmodifiableMap(totals)
    internal val estimatedBytes = totals.keys.sumOf { 256L + 4L * it.length }
    fun shows(list: SourceList, selected: String?) = list.supports(filter) &&
        ((filter.kind == null && filter.selection == null) || list.kinds != null || list.id == selected || matching.getOrDefault(list.id, 0L) > 0 || totals.getOrDefault(list.id, 0L) == 0L)
}

/** Portable library metadata and device-only source authority commit together, including offline guest edits. */
internal class SourceLibraryStore(context: Context, private val database: MediaDatabase) {
    private val context = context.applicationContext
    private var countAccount: AccountScope? = null
    private var countRevision = -1L
    private val countCache = linkedMapOf<SourceLibraryFilter, SourceLibraryCounts>()
    private fun key(ref: MediaRef) = "${ref.kind}:${ref.mediaKey}"
    private fun cipher(account: AccountScope, ref: MediaRef): SecureTokenStore {
        val identity = extensionCanonical(JsonArray(listOf(account.profileId, account.binding?.scope ?: "guest", key(ref)).map(::JsonPrimitive)))
        return SecureTokenStore(context, "source_binding_v1_${extensionSha256(identity)}")
    }
    private fun entry(row: LocalEntity): SourceLibraryEntry? {
        val ref = row.ref?.takeIf { it.sourceRef?.engine == "quickjs" } ?: return null
        return SourceLibraryEntry(ref, row.value.getValue("title").jsonPrimitive.content,
            row.value["status"]?.jsonPrimitive?.contentOrNull, row.value["isAdult"]?.jsonPrimitive?.booleanOrNull,
            row.value["savedAt"]?.jsonPrimitive?.longOrNull != null,
            row.value["currentUnitId"]?.jsonPrimitive?.contentOrNull, row.value["watchedAt"]?.jsonPrimitive?.longOrNull)
    }
    private fun SourceLibraryEntry.matches(filter: SourceLibraryFilter) = (filter.kind == null || ref.kind == filter.kind) &&
        (!filter.hideAdult || isAdult == false) && title.contains(filter.query.trim(), ignoreCase = true) && (filter.status == null || status == filter.status) &&
        (filter.selection == null || filter.selection.matches(ref))
    private fun SourceLibraryEntry.inLibrary(history: Boolean) = if (history) watchedAt != null else saved
    private fun MediaDatabase.Transaction.requireCountRevision(account: AccountScope, revision: Long) {
        requireAccountScope(account)
        if (database.libraryChanges.value != revision) throw StaleLibraryCounts()
    }

    suspend fun counts(account: AccountScope, filter: SourceLibraryFilter, revision: Long): SourceLibraryCounts {
        val query = filter.copy(query = filter.query.trim())
        val cached = database.transaction(account.profileId) {
            requireCountRevision(account, revision)
            if (countAccount != account || countRevision != revision) {
                countCache.clear(); countAccount = account; countRevision = revision
            }
            countCache[query]
        }
        if (cached != null) return cached
        val eligible = hashSetOf<com.anilili.data.model.MediaTarget>()
        var bytes = 0L; var after: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val rows = database.transaction(account.profileId) { requireCountRevision(account, revision); libraryCountRows(after) }
            if (rows.isEmpty()) break
            for (row in rows) entry(row)?.takeIf { it.matches(query) && it.inLibrary(query.history) }?.let { item ->
                if (eligible.add(item.ref.target)) bytes += 128L + 2L * (item.ref.mediaKey.length + item.ref.kind.name.length)
            }
            // shortcut: 8 MiB of count input keys; larger libraries retain paged list access without a partial count.
            check(bytes <= 8L * 1024 * 1024) { "The library is too large to count in this window" }
            after = rows.last().key
            yield()
        }
        val matching = hashMapOf<String, Long>(); val totals = hashMapOf<String, Long>()
        after = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val rows = database.transaction(account.profileId) { requireCountRevision(account, revision); listCountMembershipRows(after) }
            if (rows.isEmpty()) break
            for (row in rows) {
                totals[row.parentId] = totals.getOrDefault(row.parentId, 0L) + 1
                if (row.target in eligible) matching[row.parentId] = matching.getOrDefault(row.parentId, 0L) + 1
            }
            check(totals.size <= 20_000) { "This window has too many lists to count" }
            after = rows.last().key
            yield()
        }
        val result = SourceLibraryCounts(revision, query, matching, totals)
        return database.transaction(account.profileId) {
            requireCountRevision(account, revision)
            if (countAccount != account || countRevision != revision) {
                countCache.clear(); countAccount = account; countRevision = revision
            }
            countCache[query]?.let { return@transaction it }
            countCache[query] = result
            // shortcut: four filters within 1/32 of the heap, capped at8 MiB; larger results recalculate on demand.
            val cacheBytes = minOf(8L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 32)
            while (countCache.size > 4 || countCache.values.sumOf { it.estimatedBytes } > cacheBytes) countCache.remove(countCache.keys.first())
            result
        }
    }

    private fun binding(account: AccountScope, source: InstalledExtensionSource, item: SourceMediaItem): LocalEntity {
        require(item.profileId == account.profileId)
        val ref = item.ref
        val bound = requireNotNull(ref.sourceRef)
        require(EXTENSION_HASH.matches(source.ownerKey))
        require(bound.repositoryId == "origin-${extensionSha256(source.baseUrl.toByteArray(Charsets.UTF_8))}" &&
            "${bound.engine}:${bound.providerId}" == source.identity && source.active)
        val configuration = requireNotNull(item.configurationSha256).also { require(EXTENSION_HASH.matches(it)) }
        require(item.locator.length in 1..8192 && item.locator.none { it.code < 32 })
        val payload = buildJsonObject {
            put("owner", source.ownerKey); put("profile", account.profileId); put("ref", storageJson.encodeToJsonElement(ref))
            put("configuration", configuration); put("locator", item.locator)
        }.toString()
        require(payload.toByteArray(Charsets.UTF_8).size <= 65_536)
        return LocalEntity(LocalCollection.SOURCE_BINDING, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(ref)); put("payload", cipher(account, ref).encrypt(payload))
        })
    }

    suspend fun prepareHistory(account: AccountScope, source: InstalledExtensionSource, item: SourceMediaItem,
        unit: SourceMediaUnit, privateSession: Boolean): SourceHistoryWrite? = withContext(Dispatchers.IO) {
        require(unit.profileId == account.profileId && unit.media.target == item.ref.target && unit.configurationSha256 == item.configurationSha256)
        if (privateSession || IncognitoMode.on) return@withContext null
        SourceHistoryWrite(account, item.ref, unit.unitId, item.title, item.isAdult, binding(account, source, item))
    }

    suspend fun save(account: AccountScope, source: InstalledExtensionSource, item: SourceMediaItem, status: String) = withContext(Dispatchers.IO) {
        require(status in SOURCE_LIBRARY_STATUSES)
        val ref = item.ref
        val binding = binding(account, source, item)
        database.transaction(account.profileId) {
            requireAccountScope(account)
            val previous = entity(LocalCollection.LIBRARY, key(ref))?.value.orEmpty() - "poster"
            val now = System.currentTimeMillis()
            val metadata = LocalEntity(LocalCollection.LIBRARY, JsonObject(previous + buildJsonObject {
                put("ref", storageJson.encodeToJsonElement(ref)); put("title", item.title); put("status", status)
                put("isAdult", item.isAdult?.let(::JsonPrimitive) ?: JsonNull)
                put("savedAt", previous["savedAt"]?.jsonPrimitive?.longOrNull ?: now); put("updatedAt", now)
            }))
            put(binding); put(metadata)
            Unit
        }
    }

    suspend fun get(account: AccountScope, ref: MediaRef): SourceLibraryEntry? = database.transaction(account.profileId) {
        requireAccountScope(account)
        entity(LocalCollection.LIBRARY, key(ref))?.let(::entry)
    }

    suspend fun page(account: AccountScope, kind: MediaKind? = null, offset: Int = 0, limit: Int = 100,
        hideAdult: Boolean = true, query: String = "", status: String? = null, history: Boolean = false, groupId: String? = null,
        listId: String? = null, selection: ContentSelection? = null): SourceLibraryPage = database.transaction(account.profileId) {
        requireAccountScope(account)
        require(groupId == null || listId == null)
        if (groupId != null) { validateLocalId(groupId); checkNotNull(entity(LocalCollection.GROUP, groupId)) }
        if (listId != null) { validateLocalId(listId); checkNotNull(entity(LocalCollection.LIST, listId)) }
        val hasParent = groupId != null || listId != null
        require(limit in 1..1000 && offset in 0..Int.MAX_VALUE - limit)
        val filter = SourceLibraryFilter(kind, query, status, hideAdult, history, selection)
        val result = mutableListOf<SourceLibraryEntry>()
        var cursor = offset
        var more = true
        while (result.size < limit && cursor - offset < 1000 && more) {
            val count = minOf(100, limit - result.size, Int.MAX_VALUE - cursor)
            if (count == 0) { more = false; break }
            val start = cursor
            val rows = when {
                groupId != null -> orderedGroups(groupId, count, cursor)
                listId != null -> orderedLists(listId, count, cursor)
                else -> entities(LocalCollection.LIBRARY, kind, count, cursor)
            }
            cursor += rows.size
            more = rows.size == count
            result += rows.mapIndexedNotNull { index, row ->
                val metadata = if (!hasParent) row else row.ref?.let { entity(LocalCollection.LIBRARY, key(it)) }
                metadata?.let(::entry)?.let { if (groupId == null) it else it.copy(groupIndex = start + index) }
            }.filter { it.matches(filter) && (hasParent || it.inLibrary(history)) }
        }
        SourceLibraryPage(result, cursor.takeIf { more && it <= Int.MAX_VALUE - limit })
    }

    suspend fun open(account: AccountScope, ref: MediaRef): SavedSourceItem? = withContext(Dispatchers.IO) {
        val (metadata, encrypted) = database.transaction(account.profileId) {
            requireAccountScope(account)
            val row = entity(LocalCollection.LIBRARY, key(ref))?.let(::entry) ?: return@transaction null
            row to entity(LocalCollection.SOURCE_BINDING, key(ref))?.value?.get("payload")?.jsonPrimitive?.content
        } ?: return@withContext null
        if (encrypted == null) return@withContext null
        val raw = cipher(account, ref).decrypt(encrypted).toByteArray(Charsets.UTF_8)
        val binding = extensionJson(raw, 65_536).jsonObject
        require(binding.keys == setOf("owner", "profile", "ref", "configuration", "locator"))
        val owner = binding.getValue("owner").jsonPrimitive.content.also { require(EXTENSION_HASH.matches(it)) }
        val configuration = binding.getValue("configuration").jsonPrimitive.content.also { require(EXTENSION_HASH.matches(it)) }
        require(binding.getValue("profile").jsonPrimitive.content == account.profileId &&
            storageJson.decodeFromJsonElement<MediaRef>(binding.getValue("ref")) == metadata.ref && metadata.ref == ref)
        val locator = binding.getValue("locator").jsonPrimitive.content
        require(locator.length in 1..8192 && locator.none { it.code < 32 })
        database.transaction(account.profileId) { requireAccountScope(account) }
        SavedSourceItem(owner, SourceMediaItem(account.profileId, configuration, ref, locator, metadata.title, null,
            null, null, emptyList(), null, metadata.isAdult, null, null, null, null, null, emptyList()), metadata.unitId)
    }

    suspend fun remove(account: AccountScope, ref: MediaRef) = database.transaction(account.profileId) {
        require(ref.sourceRef?.engine == "quickjs")
        requireAccountScope(account)
        val previous = entity(LocalCollection.LIBRARY, key(ref)) ?: return@transaction
        // Bookmark removal must keep progress, custom-list metadata and the original source for history.
        put(LocalEntity(LocalCollection.LIBRARY, JsonObject(previous.value - setOf("savedAt", "status") +
            ("updatedAt" to JsonPrimitive(System.currentTimeMillis())))))
        Unit
    }
}
