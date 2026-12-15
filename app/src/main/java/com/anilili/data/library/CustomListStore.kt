package com.anilili.data.library

import android.content.SharedPreferences
import com.anilili.data.AppGraph
import com.anilili.data.auth.AccountService
import com.anilili.data.model.MediaListEntry
import com.anilili.data.remote.CustomListWrite
import com.anilili.data.remote.isCatalogueNativeMediaId
import com.anilili.data.settings.SettingsStore
import com.anilili.data.storage.*
import com.anilili.diagnostics.DiagnosticsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.IOException

/**
 * The viewer's custom lists, kept on the device and in step with the signed-in account.
 *
 * Every change lands here first and is recorded as a pending [CustomListOps]; a push then carries
 * the pending changes to the account and a refresh brings back what the account holds, with
 * anything still pending laid on top. Signed out, the changes simply wait — signing in pushes them.
 *
 * Shares `miruro_library` with [LibraryStore] so a TV profile switch swaps these with the rest of
 * the library.
 */
object CustomListStore {
    private const val KEY_LISTS = "custom_lists"
    private const val KEY_OPS = "custom_list_ops"
    private const val MAX_TITLE_WRITES_PER_SLICE = 8

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var prefs: SharedPreferences
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pushMutex = Mutex()

    private val _lists = MutableStateFlow<List<CustomList>>(emptyList())
    val lists = _lists.asStateFlow()

    /**
     * Every tag the signed-in MyAnimeList account uses, hidden ones included — what Settings offers
     * to show or hide. Empty for AniList and when signed out.
     */
    private val _malTags = MutableStateFlow<List<String>>(emptyList())
    val malTags = _malTags.asStateFlow()

    @Volatile private var ops = CustomListOps()
    @Volatile private var nativeRuntime: LegacyLibraryRuntime? = null

    internal fun init(prefs: SharedPreferences, runtime: LegacyLibraryRuntime? = null) {
        this.prefs = prefs
        nativeRuntime = runtime
        settledOps = null
        _malTags.value = emptyList()
        if (runtime != null) {
            _lists.value = emptyList(); ops = CustomListOps()
            return
        }
        _lists.value = runCatching {
            prefs.getString(KEY_LISTS, null)?.let {
                json.decodeFromString(ListSerializer(CustomList.serializer()), it)
            }
        }.getOrNull().orEmpty()
        ops = runCatching {
            prefs.getString(KEY_OPS, null)?.let { json.decodeFromString(CustomListOps.serializer(), it) }
        }.getOrNull() ?: CustomListOps()
    }

    fun list(name: String): CustomList? = _lists.value.firstOrNull { listKey(it.name) == listKey(name) }

    fun listsContaining(anilistId: Int): List<CustomList> =
        _lists.value.filter { list -> list.entries.any { it.anilistId == anilistId } }

    internal fun acceptCommitted(state: LegacyLibraryState) {
        _lists.value = state.customLists
        ops = state.customListOps
    }

    internal fun acceptAccountTags(tags: List<String>) { _malTags.value = tags }

    internal fun captureWriteTicket(): LibraryWriteTicket? = nativeRuntime?.capture()

    suspend fun create(rawName: String, entry: WatchlistEntry? = null, ticket: LibraryWriteTicket? = null): String? {
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) { createLegacy(rawName, entry) }
        val created = runtime.mutate(ticket ?: runtime.capture()) { account ->
            val name = createLegacyList(account, rawName) ?: return@mutate null
            if (entry != null) setLegacyListMember(account, name, entry, true, false)
            name
        }
        if (created != null) pushPending()
        return created
    }

    suspend fun rename(from: String, rawTo: String, ticket: LibraryWriteTicket? = null): String? {
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) { renameLegacy(from, rawTo) }
        val renamed = runtime.mutate(ticket ?: runtime.capture()) { account -> renameLegacyList(account, from, rawTo) }
        if (renamed != null) pushPending()
        return renamed
    }

    suspend fun delete(name: String, ticket: LibraryWriteTicket? = null) {
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) { deleteLegacy(name) }
        if (runtime.mutate(ticket ?: runtime.capture()) { account -> deleteLegacyList(account, name) }) pushPending()
    }

    suspend fun setMember(name: String, entry: WatchlistEntry, member: Boolean, ticket: LibraryWriteTicket? = null) {
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) { setMemberLegacy(name, entry, member) }
        val keepEmpty = AccountService.active == AccountService.MAL
        if (runtime.mutate(ticket ?: runtime.capture()) { account -> setLegacyListMember(account, name, entry, member, keepEmpty) }) pushPending()
    }

    suspend fun importLists(imported: List<CustomList>, ticket: LibraryWriteTicket? = null): Int {
        val runtime = nativeRuntime
        if (runtime == null) return withContext(Dispatchers.IO) { importListsLegacy(imported) }
        val count = runtime.mutate(ticket ?: runtime.capture()) { account -> importLegacyLists(account, imported) }
        pushPending()
        return count
    }

    /**
     * Make a new, empty list. Returns the name it was stored under, or null when the name is
     * unusable or already taken.
     */
    @Synchronized
    private fun createLegacy(rawName: String, entry: WatchlistEntry?): String? {
        val name = normalizedListName(rawName) ?: return null
        if (list(name) != null) return null
        require(entry == null || entry.anilistId != 0)
        // A list named after a MAL tag the viewer hid would vanish on the next refresh. Making it is
        // asking to see it, so the tag comes out of hiding.
        SettingsStore.hiddenMalTags.value.firstOrNull { listKey(it) == listKey(name) }?.let { tag ->
            SettingsStore.setHiddenMalTags(SettingsStore.hiddenMalTags.value - tag)
        }
        val now = System.currentTimeMillis()
        val members = listOfNotNull(entry?.copy(addedAt = now))
        val pending = if (entry != null && !isCatalogueNativeMediaId(entry.anilistId)) ops.created(name).added(name, entry.anilistId) else ops.created(name)
        update(lists = listOf(CustomList(name, members, now)) + _lists.value, ops = pending)
        SettingsStore.renameHiddenLibraryList(listKey(name))
        DiagnosticsLog.event("Custom list created")
        return name
    }

    /** Rename [from] to [rawTo], keeping its titles. Returns the new name, or null when refused. */
    @Synchronized
    private fun renameLegacy(from: String, rawTo: String): String? {
        val current = list(from) ?: return null
        val to = normalizedListName(rawTo) ?: return null
        if (to == current.name) return to
        if (listKey(to) != listKey(current.name) && list(to) != null) return null
        var next = ops.deleted(current.name).created(to)
        current.entries.forEach { entry ->
            if (!isCatalogueNativeMediaId(entry.anilistId)) next = next.added(to, entry.anilistId)
        }
        update(
            lists = _lists.value.map { if (it === current) it.copy(name = to) else it },
            ops = next,
        )
        SettingsStore.renameHiddenLibraryList(listKey(current.name), listKey(to))
        DiagnosticsLog.event("Custom list renamed titles=${current.entries.size}")
        return to
    }

    @Synchronized
    private fun deleteLegacy(name: String) {
        val current = list(name) ?: return
        update(lists = _lists.value - current, ops = ops.deleted(current.name))
        SettingsStore.renameHiddenLibraryList(listKey(current.name))
        DiagnosticsLog.event("Custom list deleted titles=${current.entries.size}")
    }

    /** Put [entry] into, or take it out of, the list called [name]. */
    @Synchronized
    private fun setMemberLegacy(name: String, entry: WatchlistEntry, member: Boolean) {
        val current = list(name) ?: return
        val present = current.entries.any { it.anilistId == entry.anilistId }
        if (present == member) return
        val entries = if (member) {
            listOf(entry.copy(addedAt = System.currentTimeMillis())) + current.entries
        } else {
            current.entries.filterNot { it.anilistId == entry.anilistId }
        }
        var next = when {
            // A catalogue-only title has no id either service knows, so it lives in the list here only.
            isCatalogueNativeMediaId(entry.anilistId) -> ops
            member -> ops.added(current.name, entry.anilistId)
            else -> ops.removed(current.name, entry.anilistId)
        }
        // MyAnimeList has no empty lists — a list is a tag, and a tag nobody carries is gone. Emptying
        // one here would read as a deletion on the next refresh; held as pending, it stays until the
        // next title is added to it, exactly as a list made here and not yet filled does.
        if (!member && entries.isEmpty() && AccountService.active == AccountService.MAL) {
            next = next.created(current.name)
        }
        update(
            lists = _lists.value.map { if (it === current) it.copy(entries = entries) else it },
            ops = next,
        )
    }

    /**
     * Take the account's lists after a refresh. [entries] is the account's whole collection;
     * [aniListNames] is AniList's own list of names, null on MyAnimeList, where the tags are the lists.
     */
    @Synchronized
    internal fun hydrateFromAccount(
        service: AccountService,
        entries: List<MediaListEntry>,
        aniListNames: List<String>?,
    ) {
        check(nativeRuntime == null) { "Native hydration belongs to the shared library transaction" }
        val projection = projectAccountLists(service, entries, aniListNames)
        val merged = mergedCustomLists(
            local = _lists.value, remoteNames = projection.names, remoteMembers = projection.members,
            ops = ops, keepLocal = ::isCatalogueNativeMediaId,
        )
        if (merged != _lists.value) commitListsAndOps(merged, ops)
        _malTags.value = projection.tags
        // Intentionally pending empty MAL lists/unmapped titles must not create a refresh loop.
        if (!ops.isEmpty && ops != settledOps) pushPending()
    }

    internal data class AccountLists(val names: List<String>, val members: Map<String, List<WatchlistEntry>>, val tags: List<String>)

    /** One projection is shared by legacy compatibility and the coordinated native snapshot. */
    internal fun projectAccountLists(service: AccountService, entries: List<MediaListEntry>, aniListNames: List<String>?): AccountLists {
        val hiddenTags = if (service == AccountService.MAL) SettingsStore.hiddenMalTags.value else emptySet()
        val tags = if (service == AccountService.MAL) {
            entries.flatMap { it.customLists }.distinctBy(::listKey).sortedBy { it.lowercase() }
        } else {
            emptyList()
        }
        fun shown(name: String) = hiddenTags.none { listKey(it) == listKey(name) }
        val members = LinkedHashMap<String, MutableList<WatchlistEntry>>()
        val tagOrder = mutableListOf<String>()
        entries.forEach { entry ->
            val media = entry.media ?: return@forEach
            entry.customLists.filter(::shown).forEach { name ->
                if (!tagOrder.containsListName(name)) tagOrder += name
                members.getOrPut(listKey(name)) { mutableListOf() } += WatchlistEntry(
                    anilistId = media.id,
                    title = media.title.preferred,
                    cover = media.coverImage.best,
                    format = media.format,
                    averageScore = media.averageScore,
                    addedAt = entry.updatedAt * 1_000L,
                )
            }
        }
        val names = (aniListNames ?: tagOrder.sortedBy { it.lowercase() }).filter(::shown)
        return AccountLists(names, members, tags)
    }

    internal fun pushAfterHydration() { if (!ops.isEmpty && ops != settledOps) pushPending() }

    /** What was left pending when the last push succeeded — pending by design, not by failure. */
    @Volatile private var settledOps: CustomListOps? = null

    /**
     * The account is being left — a sign-out, or a switch to the other service. Everything on the
     * device becomes pending again, so whichever account comes next receives these lists rather
     * than the device quietly keeping a copy of the old account's.
     */
    @Synchronized
    internal fun onAccountLeft() {
        check(nativeRuntime == null) { "Native tracker cleanup belongs to the shared library transaction" }
        _malTags.value = emptyList()
        var next = CustomListOps()
        _lists.value.forEach { list ->
            next = next.created(list.name)
            list.entries.forEach { entry ->
                if (!isCatalogueNativeMediaId(entry.anilistId)) next = next.added(list.name, entry.anilistId)
            }
        }
        ops = next
        persistOps()
    }

    /** Merge lists from a backup: same-named lists pool their titles, new ones are added. */
    @Synchronized
    private fun importListsLegacy(imported: List<CustomList>): Int {
        var lists = _lists.value
        var next = ops
        var added = 0
        imported.forEach { incoming ->
            val name = normalizedListName(incoming.name) ?: return@forEach
            val existing = lists.firstOrNull { listKey(it.name) == listKey(name) }
            val fresh = incoming.entries.filter { entry ->
                existing?.entries?.none { it.anilistId == entry.anilistId } ?: true
            }
            if (existing == null) {
                lists = lists + CustomList(name, fresh, incoming.createdAt.takeIf { it > 0 } ?: System.currentTimeMillis())
                next = next.created(name)
                added++
            } else {
                lists = lists.map { if (it === existing) it.copy(entries = fresh + it.entries) else it }
            }
            fresh.forEach { if (!isCatalogueNativeMediaId(it.anilistId)) next = next.added(name, it.anilistId) }
        }
        update(lists, next)
        return added
    }

    /** Carry pending changes to the signed-in account. Safe to call at any time; it does nothing idle. */
    fun pushPending() {
        val service = AccountService.active ?: return
        if (ops.isEmpty) return
        val runtime = nativeRuntime
        val ticket = runtime?.capture()
        scope.launch {
            pushMutex.withLock {
                if (ops.isEmpty) return@withLock
                try {
                    if (runtime != null) runtime.awaitReady(requireNotNull(ticket))
                    val unmapped = mutableSetOf<Int>()
                    var more: Boolean
                    do {
                        more = LibraryStore.accountRequest(ticket) {
                            // Read only after acquiring the provider gate: a confirmed deletion or
                            // a newer local choice may have changed the pending work while waiting.
                            val sending = ops
                            if (sending.isEmpty) return@accountRequest false
                            val result = when (service) {
                                AccountService.ANILIST -> pushToAniList(sending)
                                AccountService.MAL -> pushToMal(sending, unmapped)
                            }
                            if (runtime != null) runtime.mutate(requireNotNull(ticket)) { account -> settleLegacyListOps(account, sending, result.kept) }
                            else synchronized(this@CustomListStore) { commitListsAndOps(_lists.value, ops.minus(sending, result.kept)) }
                            settledOps = if (result.more) null else result.kept
                            result.more || ops != result.kept
                        }
                        // Release the provider gate between bounded slices so refreshes, scores
                        // and explicit removals can run even during a multi-season list import.
                        if (more) yield()
                    } while (more)
                    DiagnosticsLog.event("${service.label} custom lists pushed outstanding=${!ops.isEmpty}")
                    LibraryStore.refreshRemoteLibrary(force = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    DiagnosticsLog.throwable("${service.label} custom list push failed", error)
                }
            }
        }
    }

    private data class PushSlice(val kept: CustomListOps, val more: Boolean)

    /** Replaying the remaining plan against a fresh read skips titles already delivered. */
    private suspend fun pushToAniList(sending: CustomListOps): PushSlice {
        val repo = AppGraph.repository
        val collection = repo.aniListCollectionForCustomLists()
        val remoteNames = collection.customListNames
        val names = plannedListNames(remoteNames, sending)
        if (names != remoteNames) repo.setAniListCustomListNames(names)
        val remote = collection.lists.asSequence()
            .flatMap { it.entries }
            .filter { it.media != null }
            .distinctBy { it.media!!.id }
            .associate { it.media!!.id to RemoteMembership(it.id, it.customLists, it.hiddenFromStatusLists) }
        val changes = plannedEntryChanges(remote, sending, names, ::isCatalogueNativeMediaId)
        val slice = changes.take(MAX_TITLE_WRITES_PER_SLICE)
        val writes = slice.filterIsInstance<CustomListEntryChange.Write>()
        val deletes = slice.filterIsInstance<CustomListEntryChange.Delete>()
        repo.saveAniListCustomLists(writes.map { CustomListWrite(it.anilistId, it.lists, create = it.existing == null) })
        repo.deleteAniListEntries(deletes.map { it.entryId })
        DiagnosticsLog.event(
            "AniList custom lists written names=${names.size} titles=${writes.size} " +
                "created=${writes.count { it.existing == null }} listOnlyDeleted=${deletes.size}",
        )
        val more = changes.size > slice.size
        return PushSlice(if (more) sending else catalogueOnlyAdds(sending), more)
    }

    /** Pushes [sending] to MyAnimeList as tags; returns what must stay pending. */
    private suspend fun pushToMal(sending: CustomListOps, unmapped: MutableSet<Int>): PushSlice {
        val repo = AppGraph.repository
        val entries = repo.malAnimeList()
        val remote = entries.filter { it.media != null }
            .associate { it.media!!.id to RemoteMembership(it.id, it.customLists) }
        val canonical = _lists.value.map { it.name } + entries.flatMap { it.customLists }
        val changes = plannedEntryChanges(remote, sending, canonical) { isCatalogueNativeMediaId(it) || it in unmapped }
            .filterIsInstance<CustomListEntryChange.Write>()
        val slice = changes.take(MAX_TITLE_WRITES_PER_SLICE)
        slice.forEach { write ->
            val malId = write.existing?.entryId ?: repo.malIdFor(write.anilistId)
            if (malId == null) {
                unmapped += write.anilistId
                DiagnosticsLog.event("MAL tags skipped id=${write.anilistId}: no MAL id on AniList")
                return@forEach
            }
            repo.malSetTags(malId, write.lists, create = write.existing == null)
        }
        // Lists with nothing in them cannot exist on MAL; they stay pending, and so on this device.
        val emptyHere = sending.creates.filter { name -> list(name)?.entries.isNullOrEmpty() }
        val unmappedAdds = sending.adds.mapValues { (_, ids) -> ids.filter { it in unmapped } }
            .filterValues { it.isNotEmpty() }
        val catalogue = catalogueOnlyAdds(sending)
        val kept = CustomListOps(
            creates = emptyHere,
            adds = (unmappedAdds.keys + catalogue.adds.keys).associateWith { key ->
                (unmappedAdds[key].orEmpty() + catalogue.adds[key].orEmpty()).distinct()
            },
        )
        val more = changes.size > slice.size
        return PushSlice(if (more) sending else kept, more)
    }

    /** Catalogue-only titles have no id either service knows; their additions are kept, never sent. */
    private fun catalogueOnlyAdds(sending: CustomListOps) = CustomListOps(
        adds = sending.adds.mapValues { (_, ids) -> ids.filter(::isCatalogueNativeMediaId) }
            .filterValues { it.isNotEmpty() },
    )

    private fun update(lists: List<CustomList>, ops: CustomListOps) {
        commitListsAndOps(lists, ops)
        pushPending()
    }

    private fun commitListsAndOps(lists: List<CustomList>, ops: CustomListOps) {
        check(nativeRuntime == null) { "Native lists require the shared transaction owner" }
        if (!prefs.edit().putString(KEY_LISTS, json.encodeToString(ListSerializer(CustomList.serializer()), lists))
            .putString(KEY_OPS, json.encodeToString(CustomListOps.serializer(), ops)).commit()) throw IOException("The list change could not be stored")
        _lists.value = lists
        this.ops = ops
    }

    private fun persistLists() {
        check(nativeRuntime == null) { "Native lists require the shared transaction owner" }
        prefs.edit()
            .putString(KEY_LISTS, json.encodeToString(ListSerializer(CustomList.serializer()), _lists.value))
            .apply()
    }

    private fun persistOps() {
        check(nativeRuntime == null) { "Native lists require the shared transaction owner" }
        prefs.edit().putString(KEY_OPS, json.encodeToString(CustomListOps.serializer(), ops)).apply()
    }
}
