package com.anilili.data.extensions

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.anilili.data.storage.MediaDatabase
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl

internal data class ExtensionRepositoryRecord(
    val trust: ExtensionRepositoryTrust,
    val manifestName: String,
    val customName: String?,
    val active: Boolean,
    val lifecycle: Long,
    val lastSyncedAt: Long,
    val envelopeSha256: String?,
    val stateSha256: String?,
) {
    val displayName: String get() = customName ?: manifestName
}

/** Cached inventory may be stale; install must revalidate against the current clock and authority. */
internal data class CachedExtensionRepository(val repository: ExtensionRepositoryRecord, val feed: AcceptedExtensionFeed, val stale: Boolean)

internal fun normalizeExtensionRepositoryUrl(input: String): String {
    val raw = input.trim()
    require(raw.length in 1..512 && raw.none { it <= ' ' || it == '\\' || it == '\u007f' }) { "Invalid repository URL" }
    val url = raw.toHttpUrl()
    require(url.scheme == "https" && url.port == 443 && url.username.isEmpty() && url.password.isEmpty()
        && url.query == null && url.fragment == null) { "Repository requires an uncredentialed HTTPS URL" }
    val path = url.encodedPath.removeSuffix("manifest.json").let { if (it.endsWith("/extensions")) "$it/" else it }
    val base = url.newBuilder().encodedPath(path).build().toString()
    require(base.length <= 512)
    ExtensionRepositoryTrust("url-check", base, emptyMap())
    return base
}

/** One device authority/cache owner; constructors and inventory reads do not load source code. */
internal class ExtensionRepositoryRegistry(
    private val database: MediaDatabase,
    private val client: ExtensionFeedClient = ExtensionFeedClient(),
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    val changes get() = database.changes

    suspend fun repositories(): List<ExtensionRepositoryRecord> = database.registryTransaction {
        query("extension_repositories", null, "active=1", null, null, null, "last_synced_at DESC, base_url").use { rows ->
            buildList { while (rows.moveToNext()) add(readRow(rows)) }
        }
    }

    suspend fun add(trust: ExtensionRepositoryTrust): ExtensionRepositoryRecord {
        require(normalizeExtensionRepositoryUrl(trust.baseUrl) == trust.baseUrl)
        val approved = trust.copy(publicKeys = trust.publicKeys.toMap(), revokedKeyIds = trust.revokedKeyIds.toSet())
        require(approved.revokedKeyIds.size <= 64 && trustBytes(approved).size <= 32768)
        return database.registryTransaction(write = true) {
            val old = repository(approved.baseUrl)
            if (old != null) {
                require(old.trust == approved) { "Repository authority changed; explicit trust update required" }
                readState(old)
                if (old.active) old else old.copy(active = true, lifecycle = nextLifecycle(old)).also { save(it) }
            } else {
                val count = rawQuery("SELECT COUNT(*) FROM extension_repositories", null).use { it.moveToFirst(); it.getInt(0) }
                require(count < 64) { "Repository authority history limit reached" }
                ExtensionRepositoryRecord(approved, approved.repositoryId, null, true, 1, 0, null, null).also { save(it) }
            }
        }
    }

    suspend fun rename(url: String, name: String?) {
        val custom = name?.trim()?.takeIf(String::isNotEmpty)?.also {
            JsonPrimitive(it).extensionString(128)
            require(Charsets.UTF_8.newEncoder().canEncode(it) && it.none { character -> character < ' ' || character == '\u007f' })
        }
        val base = normalizeExtensionRepositoryUrl(url)
        database.registryTransaction(write = true) {
            val row = requireActive(base)
            save(row.copy(customName = custom))
        }
    }

    /** Called only after explicit publisher approval; stale dialogs cannot overwrite newer trust. */
    suspend fun updateTrust(previous: ExtensionRepositoryTrust, approved: ExtensionRepositoryTrust) {
        require(approved.baseUrl == previous.baseUrl && approved.repositoryId == previous.repositoryId
            && approved.revokedKeyIds.containsAll(previous.revokedKeyIds) && approved.revokedKeyIds.size <= 64
            && previous.publicKeys.all { (id, key) -> approved.publicKeys[id] == key })
        val next = approved.copy(publicKeys = approved.publicKeys.toMap(), revokedKeyIds = approved.revokedKeyIds.toSet())
        require(trustBytes(next).size <= 32768)
        database.registryTransaction(write = true) {
            val row = requireActive(previous.baseUrl)
            check(row.trust == previous) { "Repository authority changed during approval" }
            readState(row)
            save(row.copy(trust = next, lifecycle = nextLifecycle(row)))
        }
    }

    /** Tombstones retain trust/high-water; installed packages and user media have separate lifecycles. */
    suspend fun remove(url: String) {
        val base = normalizeExtensionRepositoryUrl(url)
        database.registryTransaction(write = true) {
            repository(base)?.takeIf { it.active }?.let { save(it.copy(active = false, lifecycle = nextLifecycle(it))) }
        }
    }

    suspend fun cached(url: String): CachedExtensionRepository? {
        val base = normalizeExtensionRepositoryUrl(url)
        val now = now()
        return database.registryTransaction {
            val row = repository(base)?.takeIf { it.active } ?: return@registryTransaction null
            readCache(row)?.let { feed -> CachedExtensionRepository(row, feed, feed.expiresAt <= now || feed.state.issuedAt > now + 300) }
        }
    }

    suspend fun refresh(url: String): CachedExtensionRepository {
        val base = normalizeExtensionRepositoryUrl(url)
        val (before, state) = database.registryTransaction { requireActive(base).let { it to readState(it) } }
        val candidate = client.fetchFeed(before.trust, now(), state)
        val context = currentCoroutineContext()
        return database.registryTransaction(write = true) {
            context.ensureActive()
            val current = requireActive(base)
            check(current.lifecycle == before.lifecycle && current.trust == before.trust) { "Repository changed during refresh" }
            val currentState = readState(current)
            val time = now()
            // Reverify exact bytes against the latest committed high-water, not the request's snapshot.
            val accepted = ExtensionFeedVerifier.accept(candidate.envelope, current.trust, time, currentState)
            val stateBytes = ExtensionFeedVerifier.stateBytes(accepted.state, current.trust)
            context.ensureActive()
            val updated = current.copy(manifestName = accepted.name, lastSyncedAt = time,
                envelopeSha256 = extensionSha256(candidate.envelope), stateSha256 = extensionSha256(stateBytes))
            save(updated)
            writeChunks(base, "envelope", candidate.envelope, MAX_EXTENSION_ENVELOPE_BYTES)
            writeChunks(base, "state", stateBytes, MAX_STATE_BYTES)
            CachedExtensionRepository(updated, accepted, false)
        }
    }

    private fun now(): Long = clock().also { require(it in 1..MAX_EXTENSION_INTEGER) { "Invalid repository clock" } }
    private fun nextLifecycle(row: ExtensionRepositoryRecord): Long = (row.lifecycle + 1).also { require(it in 1..MAX_EXTENSION_INTEGER) }

    private fun SQLiteDatabase.requireActive(base: String): ExtensionRepositoryRecord =
        requireNotNull(repository(base)?.takeIf { it.active }) { "Repository is not active" }

    private fun SQLiteDatabase.repository(base: String): ExtensionRepositoryRecord? =
        query("extension_repositories", null, "base_url=?", arrayOf(base), null, null, null).use {
            if (it.moveToFirst()) readRow(it) else null
        }

    private fun readRow(row: android.database.Cursor): ExtensionRepositoryRecord {
        fun text(column: String): String = row.getString(row.getColumnIndexOrThrow(column))
        fun optional(column: String): String? = row.getColumnIndexOrThrow(column).let { if (row.isNull(it)) null else row.getString(it) }
        val trust = readTrust(text("trust_json"))
        require(text("base_url") == trust.baseUrl && normalizeExtensionRepositoryUrl(trust.baseUrl) == trust.baseUrl)
        return ExtensionRepositoryRecord(trust, text("manifest_name"), optional("custom_name"),
            text("active").toInt().also { require(it in 0..1) } == 1, text("lifecycle").toLong(), text("last_synced_at").toLong(),
            optional("envelope_sha256"), optional("state_sha256")).also {
            JsonPrimitive(it.manifestName).extensionString(128)
            it.customName?.let { name -> JsonPrimitive(name).extensionString(128) }
            require(it.lifecycle in 1..MAX_EXTENSION_INTEGER && it.lastSyncedAt in 0..MAX_EXTENSION_INTEGER)
            require((it.envelopeSha256 == null) == (it.stateSha256 == null)
                && listOfNotNull(it.envelopeSha256, it.stateSha256).all(EXTENSION_HASH::matches)) { "Damaged repository cache header" }
            require((it.envelopeSha256 == null) == (it.lastSyncedAt == 0L)) { "Missing repository generation" }
        }
    }

    private fun SQLiteDatabase.save(row: ExtensionRepositoryRecord) {
        val values = ContentValues().apply {
            put("base_url", row.trust.baseUrl); put("trust_json", trustBytes(row.trust).toString(Charsets.UTF_8))
            put("manifest_name", row.manifestName); put("custom_name", row.customName); put("active", if (row.active) 1 else 0)
            put("lifecycle", row.lifecycle); put("last_synced_at", row.lastSyncedAt)
            put("envelope_sha256", row.envelopeSha256); put("state_sha256", row.stateSha256)
        }
        if (update("extension_repositories", values, "base_url=?", arrayOf(row.trust.baseUrl)) == 0) {
            insertOrThrow("extension_repositories", null, values)
        }
    }

    private fun SQLiteDatabase.readState(row: ExtensionRepositoryRecord): ExtensionFeedState? {
        val stateBytes = readChunks(row.trust.baseUrl, "state", MAX_STATE_BYTES)
        if (row.envelopeSha256 == null) {
            require(stateBytes == null && readChunks(row.trust.baseUrl, "envelope", MAX_EXTENSION_ENVELOPE_BYTES) == null) { "Unexpected repository cache" }
            return null
        }
        require(stateBytes != null && extensionSha256(stateBytes) == row.stateSha256) { "Damaged repository history preserved for recovery" }
        return ExtensionFeedVerifier.readState(stateBytes, row.trust)
    }

    private fun SQLiteDatabase.readCache(row: ExtensionRepositoryRecord): AcceptedExtensionFeed? {
        val state = readState(row) ?: return null
        val envelope = readChunks(row.trust.baseUrl, "envelope", MAX_EXTENSION_ENVELOPE_BYTES)
        require(envelope != null && extensionSha256(envelope) == row.envelopeSha256) { "Damaged repository inventory; refresh preserves its history" }
        // Authenticate expired inventory for display only; refresh/install use the current clock.
        val feed = ExtensionFeedVerifier.accept(envelope, row.trust, state.issuedAt)
        require(feed.state.sequence == state.sequence && feed.state.payloadSha256 == state.payloadSha256
            && feed.state.issuedAt == state.issuedAt && feed.state.revokedPackageHashes == state.revokedPackageHashes
            && feed.state.packages.all { (id, version) -> state.packages[id] == version }) { "Repository history disagrees with its signed cache" }
        return feed.copy(state = state)
    }

    private fun SQLiteDatabase.readChunks(base: String, kind: String, limit: Int): ByteArray? =
        query("extension_cache", arrayOf("part", "bytes"), "base_url=? AND kind=?", arrayOf(base, kind), null, null, "part").use { rows ->
            val output = ByteArrayOutputStream()
            var part = 0
            while (rows.moveToNext()) {
                val bytes = rows.getBlob(1)
                require(rows.getInt(0) == part++ && part <= (limit + CHUNK_BYTES - 1) / CHUNK_BYTES
                    && bytes.size in 1..CHUNK_BYTES && bytes.size <= limit - output.size()) { "Invalid repository cache chunks" }
                output.write(bytes)
            }
            if (part == 0) null else output.toByteArray()
        }

    private fun SQLiteDatabase.writeChunks(base: String, kind: String, bytes: ByteArray, limit: Int) {
        require(bytes.size in 1..limit)
        delete("extension_cache", "base_url=? AND kind=?", arrayOf(base, kind))
        for (offset in bytes.indices step CHUNK_BYTES) {
            insertOrThrow("extension_cache", null, ContentValues().apply {
                put("base_url", base); put("kind", kind); put("part", offset / CHUNK_BYTES)
                put("bytes", bytes.copyOfRange(offset, minOf(offset + CHUNK_BYTES, bytes.size)))
            })
        }
    }

    private fun trustBytes(trust: ExtensionRepositoryTrust): ByteArray = extensionCanonical(JsonObject(mapOf(
        "repositoryId" to JsonPrimitive(trust.repositoryId), "baseUrl" to JsonPrimitive(trust.baseUrl),
        "publicKeys" to JsonObject(trust.publicKeys.mapValues { JsonPrimitive(it.value) }),
        "revokedKeyIds" to JsonArray(trust.revokedKeyIds.sorted().map(::JsonPrimitive)),
    )))

    private fun readTrust(raw: String): ExtensionRepositoryTrust {
        val value = extensionJson(raw.toByteArray(Charsets.UTF_8), 32768)
        value.fields("repositoryId", "baseUrl", "publicKeys", "revokedKeyIds")
        val keys = value.getValue("publicKeys").extensionObject()
        require(keys.size <= 64)
        return ExtensionRepositoryTrust(value.getValue("repositoryId").extensionString(64), value.getValue("baseUrl").extensionString(512),
            keys.mapValues { it.value.extensionString(64, EXTENSION_HASH) },
            value.getValue("revokedKeyIds").extensionStrings(64, 0, 64).toSet())
    }

    companion object {
        private const val CHUNK_BYTES = 65536
        private const val MAX_STATE_BYTES = 4 * 1024 * 1024
    }
}
