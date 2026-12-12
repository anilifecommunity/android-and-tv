package com.anilili.data.library

import android.content.Context
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.extensions.*
import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.storage.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal val SOURCE_LIBRARY_STATUSES = listOf("CURRENT", "PLANNING", "COMPLETED", "PAUSED", "DROPPED", "REPEATING")
internal class SourceLibraryEntry(val ref: MediaRef, val title: String, val status: String?, val isAdult: Boolean?, val saved: Boolean,
    val unitId: String?, val watchedAt: Long?)
internal class SourceLibraryPage(val entries: List<SourceLibraryEntry>, val nextOffset: Int?)
internal class SavedSourceItem(val ownerKey: String, val item: SourceMediaItem, val unitId: String?)

/** Portable library metadata and device-only source authority commit together, including offline guest edits. */
internal class SourceLibraryStore(context: Context, private val database: MediaDatabase) {
    private val context = context.applicationContext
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
        hideAdult: Boolean = true, query: String = "", status: String? = null, history: Boolean = false): SourceLibraryPage = database.transaction(account.profileId) {
        requireAccountScope(account)
        require(limit in 1..1000 && offset in 0..Int.MAX_VALUE - limit)
        require(query.length <= 256 && (status == null || status in SOURCE_LIBRARY_STATUSES))
        val result = mutableListOf<SourceLibraryEntry>()
        var cursor = offset
        var more = true
        while (result.size < limit && cursor - offset < 1000 && more) {
            val count = minOf(100, limit - result.size, Int.MAX_VALUE - cursor)
            if (count == 0) { more = false; break }
            val rows = entities(LocalCollection.LIBRARY, kind, count, cursor)
            cursor += rows.size
            more = rows.size == count
            result += rows.mapNotNull(::entry).filter { (if (history) it.watchedAt != null else it.saved) && (!hideAdult || it.isAdult == false) &&
                it.title.contains(query.trim(), ignoreCase = true) && (status == null || it.status == status) }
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
