package com.anilili.data.extensions

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.anilili.data.storage.MediaDatabase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class NativeRepositoryState(val manifest: CloudStreamRepositoryManifest, val active: Boolean,
    val lifecycle: Long, val catalogRevision: Long, val refreshedAt: Long, val refreshFailed: Boolean) {
    override fun toString() = "NativeRepositoryState"
}
internal class NativeRepositoryListState(val repository: NativeRepositoryState, val url: String,
    val revision: Long, val refreshedAt: Long, val refreshFailed: Boolean) {
    override fun toString() = "NativeRepositoryListState"
}
internal class NativeRepositoryOfferState(val list: NativeRepositoryListState, val offer: CloudStreamPluginOffer) {
    override fun toString() = "NativeRepositoryOfferState"
}

/** Subordinate metadata cache of ExtensionRepositoryRegistry's database. Never grants code trust. */
internal class NativeRepositoryMetadataStore(private val database: MediaDatabase, private val clock: () -> Long) {
    suspend fun get(address: String): NativeRepositoryState? {
        val url = CloudStreamRepositoryFormat.repositoryUrl(address)
        return database.registryTransaction { root(url) }
    }

    suspend fun active(): List<NativeRepositoryState> = database.registryTransaction {
        query("extension_native_repositories", null, "active=1 AND format='cloudstream'", null, null, null, "base_url").use { rows ->
            buildList { while (rows.moveToNext()) add(readRoot(rows)) }
        }
    }

    suspend fun add(manifest: CloudStreamRepositoryManifest, expectedLifecycle: Long): NativeRepositoryState {
        val checked = rootFromPayload(rootPayload(manifest))
        return database.registryTransaction(write = true) {
            val old = root(checked.url)
            check((old?.lifecycle ?: 0) == expectedLifecycle) { "Native repository changed during review" }
            if (old?.active == true) old
            else {
                if (old == null) rawQuery("SELECT (SELECT COUNT(*) FROM extension_repositories)+(SELECT COUNT(*) FROM extension_native_repositories)", null).use {
                    it.moveToFirst(); require(it.getLong(0) < 64) { "Repository history limit reached" }
                }
                val state = NativeRepositoryState(checked, true, next(old?.lifecycle ?: 0), next(old?.catalogRevision ?: 0), now(), false)
                save(state); reconcileLists(state); state
            }
        }
    }

    suspend fun refresh(expected: NativeRepositoryState, manifest: CloudStreamRepositoryManifest): NativeRepositoryState {
        val checked = rootFromPayload(rootPayload(manifest))
        require(checked.url == expected.manifest.url)
        return database.registryTransaction(write = true) {
            val old = current(expected)
            val state = NativeRepositoryState(checked, true, old.lifecycle, next(old.catalogRevision), now(), false)
            save(state); reconcileLists(state); state
        }
    }

    suspend fun remove(expected: NativeRepositoryState) = database.registryTransaction(write = true) {
        val old = current(expected)
        save(NativeRepositoryState(old.manifest, false, next(old.lifecycle), next(old.catalogRevision), old.refreshedAt, false))
        // Only inventory is retired. Media, downloads and future installed-package snapshots are independent.
        delete("extension_native_lists", "base_url=?", arrayOf(old.manifest.url))
    }

    suspend fun listState(expected: NativeRepositoryState, address: String): NativeRepositoryListState {
        val url = CloudStreamRepositoryFormat.repositoryUrl(address)
        return database.registryTransaction { current(expected); list(expected, url) }
    }

    suspend fun replace(expected: NativeRepositoryListState, offers: List<CloudStreamPluginOffer>) {
        require(offers.size <= 5000 && offers.map { it.offerKey }.distinct().size == offers.size)
        val rows = offers.map {
            require(it.repositoryUrl == expected.repository.manifest.url && it.listUrl == expected.url)
            val bytes = extensionCanonical(offerPayload(it))
            require(bytes.size in 1..32768)
            // Round-trip the bounded metadata before entering a write transaction.
            val restored = offerFromPayload(expected.repository.manifest.url, expected.url, extensionJson(bytes, 32768))
            require(restored.packageKey == it.packageKey && restored.offerKey == it.offerKey)
            Triple(restored, bytes, extensionSha256(bytes))
        }
        val operation = currentCoroutineContext()
        database.registryTransaction(write = true) {
            current(expected.repository)
            val before = list(expected.repository, expected.url)
            check(before.revision == expected.revision) { "Native plugin list changed during refresh" }
            delete("extension_native_offers", "base_url=? AND list_url=?", arrayOf(expected.repository.manifest.url, expected.url))
            for ((offer, bytes, hash) in rows) {
                operation.ensureActive()
                insertOrThrow("extension_native_offers", null, ContentValues().apply {
                    put("base_url", offer.repositoryUrl); put("list_url", offer.listUrl); put("offer_key", offer.offerKey)
                    put("package_key", offer.packageKey); put("display_name", offer.name)
                    put("payload", bytes.toString(Charsets.UTF_8)); put("payload_sha256", hash); put("byte_count", bytes.size)
                })
            }
            rawQuery("SELECT COUNT(*),COALESCE(SUM(byte_count),0) FROM extension_native_offers", null).use {
                it.moveToFirst(); require(it.getLong(0) <= 20_000 && it.getLong(1) <= 32L * 1024 * 1024) { "Native metadata cache limit reached" }
            }
            update("extension_native_lists", ContentValues().apply {
                put("revision", next(before.revision)); put("refreshed_at", now()); put("refresh_failed", 0)
            }, "base_url=? AND list_url=?", arrayOf(expected.repository.manifest.url, expected.url))
            operation.ensureActive()
        }
    }

    suspend fun failed(expected: NativeRepositoryListState) = database.registryTransaction(write = true) {
        current(expected.repository)
        check(list(expected.repository, expected.url).revision == expected.revision) { "Native plugin list changed" }
        update("extension_native_lists", ContentValues().apply { put("refresh_failed", 1) },
            "base_url=? AND list_url=?", arrayOf(expected.repository.manifest.url, expected.url))
    }

    suspend fun failed(expected: NativeRepositoryState) = database.registryTransaction(write = true) {
        current(expected)
        update("extension_native_repositories", ContentValues().apply { put("refresh_failed", 1) }, "base_url=?", arrayOf(expected.manifest.url))
    }

    suspend fun page(address: String, offset: Int = 0, limit: Int = 50): List<CloudStreamPluginOffer> {
        require(offset in 0..20_000 && limit in 1..128)
        val url = CloudStreamRepositoryFormat.repositoryUrl(address)
        return database.registryTransaction {
            val repository = root(url)?.takeIf { it.active } ?: return@registryTransaction emptyList()
            query("extension_native_offers", null, "base_url=?", arrayOf(url), null, null,
                "display_name COLLATE NOCASE,package_key,offer_key", "$offset,$limit").use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        add(readOffer(repository, rows))
                    }
                }
            }
        }
    }

    /** Exact row and list generation for byte review. A page/display item is never authority. */
    suspend fun offer(expected: NativeRepositoryState, key: String): NativeRepositoryOfferState {
        require(EXTENSION_HASH.matches(key))
        return database.registryTransaction {
            val repository = current(expected)
            query("extension_native_offers", null, "base_url=? AND offer_key=?", arrayOf(repository.manifest.url, key), null, null, null).use { rows ->
                require(rows.count == 1 && rows.moveToFirst()) { "Native offer is missing or ambiguous" }
                val offer = readOffer(repository, rows)
                NativeRepositoryOfferState(list(repository, offer.listUrl), offer)
            }
        }
    }

    suspend fun requireCurrent(expected: NativeRepositoryOfferState) = database.registryTransaction { requireCurrent(this, expected) }

    internal fun requireCurrent(db: SQLiteDatabase, expected: NativeRepositoryOfferState) = with(db) {
        val repository = current(expected.list.repository)
        check(list(repository, expected.list.url).revision == expected.list.revision) { "Native plugin list changed during review" }
        query("extension_native_offers", null, "base_url=? AND list_url=? AND offer_key=?",
            arrayOf(repository.manifest.url, expected.list.url, expected.offer.offerKey), null, null, null).use { rows ->
            require(rows.count == 1 && rows.moveToFirst()) { "Native offer is no longer available" }
            check(extensionCanonical(offerPayload(readOffer(repository, rows))).contentEquals(extensionCanonical(offerPayload(expected.offer)))) {
                "Native offer metadata changed during review"
            }
        }
    }

    private fun readOffer(repository: NativeRepositoryState, row: Cursor): CloudStreamPluginOffer {
        val listUrl = row.text("list_url")
        require(row.text("base_url") == repository.manifest.url && listUrl in repository.manifest.pluginLists)
        val bytes = row.text("payload").toByteArray(Charsets.UTF_8)
        require(bytes.size == row.getInt(row.getColumnIndexOrThrow("byte_count"))
            && extensionSha256(bytes) == row.text("payload_sha256")) { "Damaged native offer metadata" }
        val offer = offerFromPayload(repository.manifest.url, listUrl, extensionJson(bytes, 32768))
        require(offer.packageKey == row.text("package_key") && offer.offerKey == row.text("offer_key")
            && offer.name == row.text("display_name")) { "Native offer headers disagree" }
        return offer
    }

    private fun SQLiteDatabase.current(expected: NativeRepositoryState): NativeRepositoryState =
        requireNotNull(root(expected.manifest.url)?.takeIf { it.active && it.lifecycle == expected.lifecycle
            && it.catalogRevision == expected.catalogRevision }) { "Native repository is no longer current" }

    private fun SQLiteDatabase.root(url: String): NativeRepositoryState? =
        query("extension_native_repositories", null, "base_url=?", arrayOf(url), null, null, null).use {
            if (it.moveToFirst()) readRoot(it) else null
        }

    private fun readRoot(row: Cursor): NativeRepositoryState {
        val bytes = row.text("payload").toByteArray(Charsets.UTF_8)
        require(extensionSha256(bytes) == row.text("payload_sha256") && row.text("format") == "cloudstream") { "Damaged native repository metadata" }
        val manifest = rootFromPayload(extensionJson(bytes, 65536))
        require(manifest.url == row.text("base_url"))
        fun number(key: String) = row.getLong(row.getColumnIndexOrThrow(key)).also { require(it in 1..MAX_EXTENSION_INTEGER) }
        return NativeRepositoryState(manifest, row.flag("active"), number("lifecycle"), number("catalog_revision"), number("refreshed_at"), row.flag("refresh_failed"))
    }

    private fun SQLiteDatabase.list(repository: NativeRepositoryState, url: String): NativeRepositoryListState {
        require(url in repository.manifest.pluginLists)
        return query("extension_native_lists", null, "base_url=? AND list_url=?", arrayOf(repository.manifest.url, url), null, null, null).use { row ->
            check(row.moveToFirst()) { "Native plugin list metadata is missing" }
            fun number(key: String) = row.getLong(row.getColumnIndexOrThrow(key)).also { require(it in 0..MAX_EXTENSION_INTEGER) }
            NativeRepositoryListState(repository, url, number("revision"), number("refreshed_at"), row.flag("refresh_failed"))
        }
    }

    private fun SQLiteDatabase.save(state: NativeRepositoryState) {
        val bytes = extensionCanonical(rootPayload(state.manifest)).also { require(it.size in 1..65536) }
        val values = ContentValues().apply {
            put("base_url", state.manifest.url); put("format", "cloudstream"); put("active", if (state.active) 1 else 0)
            put("lifecycle", state.lifecycle); put("catalog_revision", state.catalogRevision); put("refreshed_at", state.refreshedAt)
            put("refresh_failed", if (state.refreshFailed) 1 else 0); put("payload", bytes.toString(Charsets.UTF_8)); put("payload_sha256", extensionSha256(bytes))
        }
        if (update("extension_native_repositories", values, "base_url=?", arrayOf(state.manifest.url)) == 0)
            insertOrThrow("extension_native_repositories", null, values)
    }

    private fun SQLiteDatabase.reconcileLists(state: NativeRepositoryState) {
        query("extension_native_lists", arrayOf("list_url"), "base_url=?", arrayOf(state.manifest.url), null, null, null).use { rows ->
            val removed = buildList { while (rows.moveToNext()) if (rows.getString(0) !in state.manifest.pluginLists) add(rows.getString(0)) }
            removed.forEach { delete("extension_native_lists", "base_url=? AND list_url=?", arrayOf(state.manifest.url, it)) }
        }
        for (url in state.manifest.pluginLists) insertWithOnConflict("extension_native_lists", null, ContentValues().apply {
            put("base_url", state.manifest.url); put("list_url", url); put("revision", 0); put("refreshed_at", 0); put("refresh_failed", 0)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun now() = clock().also { require(it in 1..MAX_EXTENSION_INTEGER) }
    private fun next(value: Long) = (value + 1).also { require(value in 0 until MAX_EXTENSION_INTEGER && it in 1..MAX_EXTENSION_INTEGER) }
    private fun Cursor.text(key: String): String = getString(getColumnIndexOrThrow(key))
    private fun Cursor.flag(key: String): Boolean = getInt(getColumnIndexOrThrow(key)).also { require(it in 0..1) } == 1

    private fun rootPayload(root: CloudStreamRepositoryManifest) = buildJsonObject {
        put("url", root.url); put("name", root.name); put("description", root.description?.let(::JsonPrimitive) ?: JsonNull)
        put("pluginLists", JsonArray(root.pluginLists.map(::JsonPrimitive))); put("iconUrl", root.iconUrl?.let(::JsonPrimitive) ?: JsonNull)
        put("metadataSha256", root.metadataSha256)
    }

    private fun rootFromPayload(row: JsonObject): CloudStreamRepositoryManifest {
        row.fields("url", "name", "description", "pluginLists", "iconUrl", "metadataSha256")
        val url = row.getValue("url").extensionString(512).also { require(CloudStreamRepositoryFormat.repositoryUrl(it) == it) }
        val lists = row.getValue("pluginLists").extensionArray(64).map { it.extensionString(512).also { address -> require(CloudStreamRepositoryFormat.repositoryUrl(address) == address) } }
        require(lists.distinct().size == lists.size)
        return CloudStreamRepositoryManifest(url, row.getValue("name").extensionString(128), row.sourceText("description", 4096), lists,
            row.sourceText("iconUrl", 8192)?.also(::publicArtifact), row.getValue("metadataSha256").extensionString(64, EXTENSION_HASH))
    }

    private fun offerPayload(offer: CloudStreamPluginOffer) = buildJsonObject {
        put("internalName", offer.internalName); put("explicit", offer.explicitPackageIdentity); put("name", offer.name); put("url", offer.downloadUrl)
        put("version", offer.declaredVersion?.let(::JsonPrimitive) ?: JsonNull); put("language", offer.language?.let(::JsonPrimitive) ?: JsonNull)
        put("tvTypes", JsonArray(offer.tvTypes.map(::JsonPrimitive))); put("iconUrl", offer.iconUrl?.let(::JsonPrimitive) ?: JsonNull); put("metadataSha256", offer.metadataSha256)
    }

    private fun offerFromPayload(repo: String, list: String, row: JsonObject): CloudStreamPluginOffer {
        row.fields("internalName", "explicit", "name", "url", "version", "language", "tvTypes", "iconUrl", "metadataSha256")
        val version = row["version"]?.takeUnless { it == JsonNull }?.let {
            (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.longOrNull?.also { number -> require(number in -1..Int.MAX_VALUE.toLong()) }?.toInt()
                ?: error("Damaged native package version")
        }
        return CloudStreamPluginOffer(repo, list, row.getValue("internalName").extensionString(128), requireNotNull(row.sourceBoolean("explicit")),
            row.getValue("name").extensionString(128), row.getValue("url").extensionString(8192).also(::publicArtifact), version, row.sourceText("language", 16),
            row.getValue("tvTypes").extensionStrings(64, 0, 64), row.sourceText("iconUrl", 8192)?.also(::publicArtifact),
            row.getValue("metadataSha256").extensionString(64, EXTENSION_HASH))
    }

    private fun publicArtifact(value: String) { requireSourceUrl(requireNotNull(value.toHttpUrlOrNull()) { "Invalid native artifact location" }) }
}
