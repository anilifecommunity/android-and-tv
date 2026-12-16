package com.anilili.data.extensions

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.anilili.data.storage.MediaDatabase
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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

internal fun extensionSourceOfferKey(base: String, identity: String): String {
    require(normalizeExtensionRepositoryUrl(base) == base && identity.startsWith("quickjs:") && EXTENSION_ID.matches(identity.removePrefix("quickjs:")))
    return extensionSha256(JsonArray(listOf(base, identity).map(::JsonPrimitive)).toString().toByteArray(Charsets.UTF_8))
}

/** One device authority/cache owner; constructors and inventory reads do not load source code. */
internal class ExtensionRepositoryRegistry(
    private val database: MediaDatabase,
    private val client: ExtensionFeedClient = ExtensionFeedClient(),
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private data class StageContext(val repository: ExtensionRepositoryRecord, val source: ExtensionPackage,
        val envelope: ByteArray, val ownerKey: String, val installationLifecycle: Long, val cachedArtifacts: List<ByteArray?>)
    val changes get() = database.registryChanges
    private val nativeMetadata by lazy { NativeRepositoryMetadataStore(database, clock) }
    internal fun nativePackages(preferences: NativeSourcePreferences) = NativePackageStore(database, nativeMetadata, preferences, clock)

    // Native inventory shares this device-local owner. These methods never grant execution trust.
    suspend fun cloudStreamRepositories() = nativeMetadata.active()
    suspend fun cloudStreamRepository(address: String) = nativeMetadata.get(address)
    suspend fun addCloudStreamRepository(manifest: CloudStreamRepositoryManifest, expectedLifecycle: Long) = nativeMetadata.add(manifest, expectedLifecycle)
    suspend fun refreshCloudStreamRepository(expected: NativeRepositoryState, manifest: CloudStreamRepositoryManifest) = nativeMetadata.refresh(expected, manifest)
    suspend fun removeCloudStreamRepository(expected: NativeRepositoryState) = nativeMetadata.remove(expected)
    suspend fun cloudStreamList(expected: NativeRepositoryState, address: String) = nativeMetadata.listState(expected, address)
    suspend fun cacheCloudStreamOffers(expected: NativeRepositoryListState, offers: List<CloudStreamPluginOffer>) = nativeMetadata.replace(expected, offers)
    suspend fun cloudStreamRefreshFailed(expected: NativeRepositoryState) = nativeMetadata.failed(expected)
    suspend fun cloudStreamRefreshFailed(expected: NativeRepositoryListState) = nativeMetadata.failed(expected)
    suspend fun cloudStreamOffers(address: String, offset: Int = 0, limit: Int = 50) = nativeMetadata.page(address, offset, limit)
    suspend fun reviewCloudStreamOffer(repository: NativeRepositoryState, key: String) = nativeMetadata.offer(repository, key)
    suspend fun requireCurrentCloudStreamOffer(expected: NativeRepositoryOfferState) = nativeMetadata.requireCurrent(expected)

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
                val count = rawQuery("SELECT (SELECT COUNT(*) FROM extension_repositories)+(SELECT COUNT(*) FROM extension_native_repositories)", null).use { it.moveToFirst(); it.getInt(0) }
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

    /** Explicit install/update staging only. Listing and startup never download or evaluate source code. */
    suspend fun stagePackage(url: String, identity: String, expectedEntrySha256: String,
        appVersionCode: Long, androidApi: Int, abi: String): StagedExtensionPackage = withContext(Dispatchers.IO) {
        val base = normalizeExtensionRepositoryUrl(url)
        val intent = database.registryTransaction {
            val row = requireActive(base)
            val feed = requireNotNull(readCache(row)) { "Repository has no verified inventory" }
            val time = now()
            require(feed.expiresAt > time && feed.state.issuedAt <= time + 300) { "Refresh expired source inventory before installation" }
            val source = requireNotNull(feed.packages.singleOrNull { it.identity == identity }) { "Source offer is unavailable" }
            require(source.entrySha256 == expectedEntrySha256) { "Source offer changed" }
            require(source.compatibility(appVersionCode, androidApi, abi) == null) { "Source is incompatible with this runtime" }
            val owner = sourceOwner(base, identity)
            StageContext(row, source, requireNotNull(readChunks(base, "envelope", MAX_EXTENSION_ENVELOPE_BYTES)),
                owner, installation(owner)?.lifecycle ?: 0, listOf(source.code, source.licence, source.provenance).map { cachedArtifact(it) })
        }
        // At most three bounded downloads; verified cached bytes share storage, never publisher authority.
        val artifacts = coroutineScope {
            listOf(intent.source.code, intent.source.licence, intent.source.provenance).mapIndexed { index, artifact ->
                async { intent.cachedArtifacts[index] ?: client.fetchArtifact(intent.repository.trust, artifact) }
            }.awaitAll()
        }
        currentCoroutineContext().ensureActive()
        StagedExtensionPackage(intent.repository, intent.envelope, identity, expectedEntrySha256,
            intent.ownerKey, intent.installationLifecycle,
            artifacts[0], artifacts[1], artifacts[2], now())
    }

    /** Inventory headers only: no source evaluation or all-package artifact reads. */
    suspend fun installedSources(): List<InstalledExtensionSource> = database.registryTransaction {
        query("extension_installations", null, "active=1", null, null, null, "owner_key").use { rows ->
            buildList { while (rows.moveToNext()) add(readInstallation(rows)) }
        }
    }

    suspend fun installationFor(url: String, identity: String): InstalledExtensionSource? {
        val base = normalizeExtensionRepositoryUrl(url)
        return database.registryTransaction { installation(sourceOwner(base, identity)) }
    }

    suspend fun reviewSource(url: String, identity: String): ExtensionSourceReview {
        val base = normalizeExtensionRepositoryUrl(url)
        return database.registryTransaction { sourceReview(base, identity) }
    }

    /** Explicit equivalence review only. Feed signatures do not prove a common author or permit credential transfer. */
    suspend fun approveSourceAlias(primary: ExtensionSourceReview, alternate: ExtensionSourceReview,
        appVersionCode: Long, androidApi: Int, abi: String,
        retireAlternateLifecycle: Long? = null): String = database.registryTransaction(write = true) {
        fun current(review: ExtensionSourceReview): ExtensionSourceReview {
            val value = sourceReview(review.repository.trust.baseUrl, review.source.identity)
            check(value.repository.trust == review.repository.trust && value.repository.lifecycle == review.repository.lifecycle
                && value.source == review.source && value.ownerKey == review.ownerKey
                && value.installation?.lifecycle == review.installation?.lifecycle) { "Source review changed before approval" }
            return value
        }
        val keep = current(primary)
        val duplicate = current(alternate)
        if (keep.ownerKey == duplicate.ownerKey) return@registryTransaction keep.ownerKey
        val first = keep.source
        val second = duplicate.source
        require(first.engine == second.engine && first.contentKinds == second.contentKinds
            && first.capabilities == second.capabilities && first.humanLanguages.toSet() == second.humanLanguages.toSet()
            && first.visibility == second.visibility && first.licenceId == second.licenceId) { "Source variants must remain separate" }
        require((first.versionCode != second.versionCode && first.version != second.version) || first.code.sha256 == second.code.sha256) { "Same-version source bytes conflict" }
        if (duplicate.installation?.active == true) {
            require(keep.installation?.active == true && retireAlternateLifecycle == duplicate.installation.lifecycle) { "Choose the installed source to keep explicitly" }
            loadInstallation(keep.installation, appVersionCode, androidApi, abi)
            val before = duplicate.installation
            val lifecycle = (before.lifecycle + 1).also { require(it in 1..MAX_EXTENSION_INTEGER) }
            saveInstallation(before.copy(active = false, lifecycle = lifecycle, previousEntrySha256 = null))
        }
        rawQuery("SELECT COUNT(*) FROM extension_source_aliases", null).use {
            it.moveToFirst(); require(it.getInt(0) < 4096) { "Source alias limit reached" }
        }
        fun evidence(review: ExtensionSourceReview) = JsonObject(mapOf(
            "baseUrl" to JsonPrimitive(review.repository.trust.baseUrl), "identity" to JsonPrimitive(review.source.identity),
            "entrySha256" to JsonPrimitive(review.source.entrySha256), "codeSha256" to JsonPrimitive(review.source.code.sha256),
            "provenanceSha256" to JsonPrimitive(review.source.provenance.sha256),
            "envelopeSha256" to JsonPrimitive(review.repository.envelopeSha256),
        ))
        val review = extensionCanonical(JsonObject(mapOf(
            "format" to JsonPrimitive("anilife.source-alias.v1"), "from" to JsonPrimitive(duplicate.ownerKey),
            "to" to JsonPrimitive(keep.ownerKey), "approvedAt" to JsonPrimitive(now()),
            "approval" to JsonPrimitive("explicit-source-equivalence"), "primary" to evidence(keep), "alternate" to evidence(duplicate),
        )))
        require(review.size <= 32768)
        insertOrThrow("extension_source_aliases", null, ContentValues().apply {
            put("offer_key", duplicate.ownerKey); put("owner_key", keep.ownerKey)
            put("review_sha256", extensionSha256(review)); put("review_json", review.toString(Charsets.UTF_8))
        })
        pruneInstalledArtifacts()
        keep.ownerKey
    }

    private fun SQLiteDatabase.sourceReview(base: String, identity: String): ExtensionSourceReview {
        val row = requireActive(base)
        val feed = requireNotNull(readCache(row)) { "Repository has no verified source inventory" }
        val time = now()
        require(feed.expiresAt > time && feed.state.issuedAt <= time + 300) { "Refresh expired source inventory before review" }
        val source = requireNotNull(feed.packages.singleOrNull { it.identity == identity }) { "Source offer is unavailable" }
        val owner = sourceOwner(base, identity)
        return ExtensionSourceReview(row, source, owner, installation(owner))
    }

    /** Staging is not consent to switch an existing installation's selected repository. */
    suspend fun commitPackage(staged: StagedExtensionPackage, appVersionCode: Long, androidApi: Int, abi: String): InstalledExtensionSource {
        val context = currentCoroutineContext()
        return database.registryTransaction(write = true) {
            context.ensureActive()
            val row = requireActive(staged.repository.trust.baseUrl)
            check(row.lifecycle == staged.repository.lifecycle && row.trust == staged.repository.trust) { "Repository approval changed during staging" }
            val feed = requireNotNull(readCache(row))
            val time = now()
            require(feed.expiresAt > time && feed.state.issuedAt <= time + 300) { "Source inventory expired during staging" }
            val source = requireNotNull(feed.packages.singleOrNull { it.identity == staged.source.identity }) { "Source offer was removed" }
            require(source == staged.source && source.compatibility(appVersionCode, androidApi, abi) == null) { "Source offer or compatibility changed" }
            val owner = sourceOwner(row.trust.baseUrl, source.identity)
            check(owner == staged.ownerKey) { "Source ownership changed during staging" }
            val before = installation(owner)
            check((before?.lifecycle ?: 0) == staged.expectedInstallationLifecycle) { "Installation changed during staging" }
            require(before?.active != true || before.baseUrl == row.trust.baseUrl && before.identity == source.identity) { "Select a different source origin explicitly" }
            if (before?.active != true) rawQuery("SELECT (SELECT COUNT(*) FROM extension_installations WHERE active=1)+($NATIVE_ACTIVE_SOURCE_COUNT)", null).use {
                it.moveToFirst(); require(it.getInt(0) < 128) { "Installed source limit reached" }
            }
            val lifecycle = ((before?.lifecycle ?: 0) + 1).also { require(it in 1..MAX_EXTENSION_INTEGER) }
            val current = InstalledExtensionSource(owner, row.trust.baseUrl, source.identity, source.name, source.version,
                source.versionCode, source.entrySha256, lifecycle, true,
                if (before?.active == true && before.entrySha256 != source.entrySha256) before.entrySha256 else before?.previousEntrySha256)
            if (before == null) saveInstallation(current.copy(active = false, previousEntrySha256 = null))
            putArtifact(staged.envelopeSha256, staged.envelopeBytes())
            putArtifact(source.code.sha256, staged.codeBytes())
            putArtifact(source.licence.sha256, staged.licenceBytes())
            putArtifact(source.provenance.sha256, staged.provenanceBytes())
            val snapshot = ContentValues().apply {
                put("owner_key", owner); put("envelope_sha256", staged.envelopeSha256); put("base_url", row.trust.baseUrl)
                put("identity", source.identity); put("entry_sha256", source.entrySha256); put("code_sha256", source.code.sha256)
                put("licence_sha256", source.licence.sha256); put("provenance_sha256", source.provenance.sha256)
            }
            if (update("extension_package_snapshots", snapshot, "owner_key=? AND entry_sha256=?", arrayOf(owner, source.entrySha256)) == 0)
                insertOrThrow("extension_package_snapshots", null, snapshot)
            saveInstallation(current)
            pruneInstalledArtifacts()
            rawQuery("SELECT (SELECT COALESCE(SUM(byte_count),0) FROM extension_artifacts)+($NATIVE_INSTALLED_BYTES)", null).use {
                it.moveToFirst(); require(it.getLong(0) <= 128L * 1024 * 1024) { "Installed source storage limit reached" }
            }
            context.ensureActive()
            current
        }
    }

    /** Offline loads retain installed code, while applying the latest locally accepted authority/revocations. */
    suspend fun loadInstalledPackage(ownerKey: String, appVersionCode: Long, androidApi: Int, abi: String): InstalledExtensionPackage =
        database.registryTransaction {
            val installed = requireNotNull(installation(ownerKey)?.takeIf { it.active }) { "Source is not installed" }
            loadInstallation(installed, appVersionCode, androidApi, abi)
        }

    private fun SQLiteDatabase.loadInstallation(installed: InstalledExtensionSource, appVersionCode: Long, androidApi: Int, abi: String): InstalledExtensionPackage {
        require(installed.active)
        val artifacts = loadSnapshot(installed.ownerKey, installed.entrySha256, appVersionCode, androidApi, abi)
        require(snapshotOrigin(installed.ownerKey, installed.entrySha256) == installed.baseUrl
            && artifacts.source.identity == installed.identity && artifacts.source.entrySha256 == installed.entrySha256
            && artifacts.source.name == installed.name && artifacts.source.version == installed.version
            && artifacts.source.versionCode == installed.versionCode) { "Installed source headers disagree with signed bytes" }
        return InstalledExtensionPackage(installed, artifacts, installationAuthority(installed))
    }

    /** Cheap invalidation token for active contexts; unchanged library writes do not reload code. */
    suspend fun installedAuthority(ownerKey: String): String = database.registryTransaction {
        installationAuthority(requireNotNull(installation(ownerKey)?.takeIf { it.active }) { "Source is not installed" })
    }

    private fun SQLiteDatabase.installationAuthority(installed: InstalledExtensionSource): String {
        val row = requireNotNull(repository(installed.baseUrl)) { "Installed publisher approval is missing" }
        return extensionSha256(extensionCanonical(JsonObject(mapOf(
            "owner" to JsonPrimitive(installed.ownerKey), "origin" to JsonPrimitive(installed.baseUrl),
            "identity" to JsonPrimitive(installed.identity), "entry" to JsonPrimitive(installed.entrySha256),
            "installation" to JsonPrimitive(installed.lifecycle),
            "trust" to extensionJson(trustBytes(row.trust), 32768), "history" to JsonPrimitive(row.stateSha256),
        ))))
    }

    suspend fun uninstallSource(ownerKey: String, expectedLifecycle: Long) {
        database.registryTransaction(write = true) {
            val before = requireNotNull(installation(ownerKey)) { "Source is unknown" }
            check(before.lifecycle == expectedLifecycle) { "Installation changed before removal" }
            val lifecycle = (before.lifecycle + 1).also { require(it in 1..MAX_EXTENSION_INTEGER) }
            saveInstallation(before.copy(active = false, lifecycle = lifecycle, previousEntrySha256 = null))
            pruneInstalledArtifacts()
        }
    }

    suspend fun rollbackSource(ownerKey: String, expectedLifecycle: Long, appVersionCode: Long, androidApi: Int, abi: String): InstalledExtensionSource =
        database.registryTransaction(write = true) {
            val before = requireNotNull(installation(ownerKey)?.takeIf { it.active }) { "Source is not installed" }
            check(before.lifecycle == expectedLifecycle) { "Installation changed before rollback" }
            val previous = requireNotNull(before.previousEntrySha256) { "No previous verified source version" }
            val source = loadSnapshot(ownerKey, previous, appVersionCode, androidApi, abi).source
            val origin = snapshotOrigin(ownerKey, previous)
            require(origin == before.baseUrl && source.identity == before.identity) { "Previous source requires an explicit origin choice" }
            val lifecycle = (before.lifecycle + 1).also { require(it in 1..MAX_EXTENSION_INTEGER) }
            before.copy(name = source.name, version = source.version, versionCode = source.versionCode, entrySha256 = source.entrySha256,
                lifecycle = lifecycle, previousEntrySha256 = before.entrySha256)
                .also { saveInstallation(it) }
        }

    /** Display grouping only; install/execute paths independently resolve and validate current authority. */
    suspend fun reviewedSourceAliases(): Map<String, String> = database.registryTransaction {
        query("extension_source_aliases", null, null, null, null, null, null).use { rows ->
            buildMap {
                while (rows.moveToNext()) {
                    require(size < 4096) { "Source alias limit" }
                    val key = rows.getString(rows.getColumnIndexOrThrow("offer_key"))
                    put(key, readSourceAlias(rows, key))
                }
            }
        }
    }

    private fun readSourceAlias(row: android.database.Cursor, key: String): String {
        val target = row.getString(row.getColumnIndexOrThrow("owner_key"))
        val raw = row.getString(row.getColumnIndexOrThrow("review_json")).toByteArray(Charsets.UTF_8)
        require(EXTENSION_HASH.matches(key) && EXTENSION_HASH.matches(target)
            && extensionSha256(raw) == row.getString(row.getColumnIndexOrThrow("review_sha256"))) { "Damaged source alias approval" }
        val review = extensionJson(raw, 32768)
        require(review["format"] == JsonPrimitive("anilife.source-alias.v1") && review["from"] == JsonPrimitive(key)
            && review["to"] == JsonPrimitive(target)) { "Source alias approval changed" }
        return target
    }

    private fun SQLiteDatabase.sourceOwner(base: String, identity: String): String {
        var key = extensionSourceOfferKey(base, identity)
        val visited = mutableSetOf<String>()
        repeat(64) {
            require(visited.add(key)) { "Source alias cycle preserved for recovery" }
            val next = query("extension_source_aliases", null, "offer_key=?", arrayOf(key), null, null, null).use { row ->
                if (!row.moveToFirst()) null else readSourceAlias(row, key)
            } ?: return key
            key = next
        }
        error("Source alias chain limit")
    }

    private fun SQLiteDatabase.installation(ownerKey: String): InstalledExtensionSource? {
        require(EXTENSION_HASH.matches(ownerKey))
        return query("extension_installations", null, "owner_key=?", arrayOf(ownerKey), null, null, null).use {
            if (it.moveToFirst()) readInstallation(it) else null
        }
    }

    private fun readInstallation(row: android.database.Cursor): InstalledExtensionSource {
        fun text(name: String) = row.getString(row.getColumnIndexOrThrow(name))
        fun optional(name: String): String? = row.getColumnIndexOrThrow(name).let { if (row.isNull(it)) null else row.getString(it) }
        return InstalledExtensionSource(text("owner_key"), text("base_url"), text("identity"), text("name"), text("version"),
            text("version_code").toLong(), text("entry_sha256"), text("lifecycle").toLong(),
            text("active").toInt().also { require(it in 0..1) } == 1, optional("previous_entry_sha256")).also {
            extensionSourceOfferKey(it.baseUrl, it.identity)
            require(EXTENSION_HASH.matches(it.ownerKey) && EXTENSION_HASH.matches(it.entrySha256)
                && listOfNotNull(it.previousEntrySha256).all(EXTENSION_HASH::matches)
                && it.lifecycle in 1..MAX_EXTENSION_INTEGER && it.versionCode in 1..MAX_EXTENSION_INTEGER
                && (it.active || it.previousEntrySha256 == null)) { "Damaged installation header" }
            JsonPrimitive(it.name).extensionString(128); JsonPrimitive(it.version).extensionString(64)
        }
    }

    private fun SQLiteDatabase.saveInstallation(row: InstalledExtensionSource) {
        val values = ContentValues().apply {
            put("owner_key", row.ownerKey); put("base_url", row.baseUrl); put("identity", row.identity); put("name", row.name)
            put("version", row.version); put("version_code", row.versionCode); put("entry_sha256", row.entrySha256)
            put("lifecycle", row.lifecycle); put("active", if (row.active) 1 else 0)
            put("previous_entry_sha256", row.previousEntrySha256)
        }
        if (update("extension_installations", values, "owner_key=?", arrayOf(row.ownerKey)) == 0) insertOrThrow("extension_installations", null, values)
    }

    private fun SQLiteDatabase.snapshotOrigin(ownerKey: String, entrySha256: String): String =
        query("extension_package_snapshots", arrayOf("base_url"), "owner_key=? AND entry_sha256=?", arrayOf(ownerKey, entrySha256), null, null, null).use {
            require(it.moveToFirst()) { "Installed source snapshot is missing" }; it.getString(0)
        }

    private fun SQLiteDatabase.loadSnapshot(ownerKey: String, entrySha256: String, appVersionCode: Long, androidApi: Int, abi: String): ExtensionPackageBytes =
        query("extension_package_snapshots", null, "owner_key=? AND entry_sha256=?", arrayOf(ownerKey, entrySha256), null, null, null).use { row ->
            require(row.moveToFirst()) { "Installed source snapshot is missing" }
            fun text(name: String) = row.getString(row.getColumnIndexOrThrow(name))
            val publisher = requireNotNull(repository(text("base_url"))) { "Installed publisher approval is missing" }
            val state = requireNotNull(readState(publisher)) { "Installed publisher history is missing" }
            val envelope = requireNotNull(readArtifact(text("envelope_sha256"), MAX_EXTENSION_ENVELOPE_BYTES))
            val authenticated = ExtensionFeedVerifier.authenticate(envelope, publisher.trust)
            val issuedAt = authenticated.payload.getValue("issuedAt").extensionInteger()
            val source = ExtensionFeedVerifier.accept(envelope, publisher.trust, issuedAt).packages.single { it.identity == text("identity") }
            val high = requireNotNull(state.packages[source.identity]) { "Installed source is absent from accepted history" }
            require(source.versionCode < high.versionCode || source.versionCode == high.versionCode && source.entrySha256 == high.entrySha256) { "Installed source exceeds accepted history" }
            require(source.code.sha256 !in state.revokedPackageHashes && source.entrySha256 == text("entry_sha256")
                && source.code.sha256 == text("code_sha256") && source.licence.sha256 == text("licence_sha256")
                && source.provenance.sha256 == text("provenance_sha256") && source.compatibility(appVersionCode, androidApi, abi) == null) { "Installed source is revoked, damaged or incompatible" }
            ExtensionPackageBytes(source, requireNotNull(readArtifact(source.code.sha256, MAX_EXTENSION_PAYLOAD_BYTES)),
                requireNotNull(readArtifact(source.licence.sha256, MAX_EXTENSION_PAYLOAD_BYTES)), requireNotNull(readArtifact(source.provenance.sha256, MAX_EXTENSION_PAYLOAD_BYTES)))
        }

    private fun SQLiteDatabase.readArtifact(hash: String, limit: Int): ByteArray? {
        require(EXTENSION_HASH.matches(hash))
        val size = query("extension_artifacts", arrayOf("byte_count"), "sha256=?", arrayOf(hash), null, null, null).use {
            if (!it.moveToFirst()) return null
            it.getLong(0).also { size -> require(size in 1..limit.toLong()) { "Installed artifact byte limit" } }.toInt()
        }
        return query("extension_artifact_chunks", arrayOf("part", "bytes"), "sha256=?", arrayOf(hash), null, null, "part").use { rows ->
            val output = ByteArrayOutputStream()
            var part = 0
            while (rows.moveToNext()) {
                val bytes = rows.getBlob(1)
                require(rows.getInt(0) == part++ && part <= 32 && bytes.size in 1..CHUNK_BYTES && bytes.size <= size - output.size()) { "Damaged installed artifact chunks" }
                output.write(bytes)
            }
            output.toByteArray().also { require(it.size == size && extensionSha256(it) == hash) { "Installed artifact integrity failure" } }
        }
    }

    private fun SQLiteDatabase.cachedArtifact(artifact: ExtensionArtifact): ByteArray? = try {
        // Each offer's authority is checked before sharing immutable bytes; this never merges publisher trust.
        readArtifact(artifact.sha256, MAX_EXTENSION_PAYLOAD_BYTES)?.also { ExtensionFeedVerifier.verifyArtifact(it, artifact) }
    } catch (_: IllegalArgumentException) { null }

    private fun SQLiteDatabase.putArtifact(hash: String, bytes: ByteArray) {
        require(bytes.size in 1..MAX_EXTENSION_ENVELOPE_BYTES && extensionSha256(bytes) == hash)
        val existing = try { readArtifact(hash, MAX_EXTENSION_ENVELOPE_BYTES) } catch (_: IllegalArgumentException) { null }
        if (existing?.contentEquals(bytes) == true) return
        val values = ContentValues().apply { put("sha256", hash); put("byte_count", bytes.size) }
        if (update("extension_artifacts", values, "sha256=?", arrayOf(hash)) == 0) insertOrThrow("extension_artifacts", null, values)
        // Repair only exact independently verified bytes, never trust/history or a different package version.
        delete("extension_artifact_chunks", "sha256=?", arrayOf(hash))
        for (offset in bytes.indices step CHUNK_BYTES) insertOrThrow("extension_artifact_chunks", null, ContentValues().apply {
            put("sha256", hash); put("part", offset / CHUNK_BYTES); put("bytes", bytes.copyOfRange(offset, minOf(offset + CHUNK_BYTES, bytes.size)))
        })
    }

    private fun SQLiteDatabase.pruneInstalledArtifacts() {
        execSQL("DELETE FROM extension_package_snapshots WHERE NOT EXISTS (SELECT 1 FROM extension_installations WHERE extension_installations.owner_key=extension_package_snapshots.owner_key AND active=1 AND (extension_installations.entry_sha256=extension_package_snapshots.entry_sha256 OR previous_entry_sha256=extension_package_snapshots.entry_sha256))")
        execSQL("DELETE FROM extension_artifacts WHERE sha256 NOT IN (SELECT envelope_sha256 FROM extension_package_snapshots UNION SELECT code_sha256 FROM extension_package_snapshots UNION SELECT licence_sha256 FROM extension_package_snapshots UNION SELECT provenance_sha256 FROM extension_package_snapshots)")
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
