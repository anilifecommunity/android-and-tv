package com.anilili.data.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import com.anilili.data.model.MediaTarget
import com.anilili.data.model.ReadingDownloadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

internal const val MEDIA_DATABASE_VERSION = 16

internal class AccountScope internal constructor(internal val profileId: String, internal val binding: CloudBinding?) {
    override fun equals(other: Any?) = other is AccountScope && profileId == other.profileId && binding == other.binding
    override fun hashCode() = 31 * profileId.hashCode() + (binding?.hashCode() ?: 0)
    override fun toString() = "AccountScope"
}

internal open class StaleAccountScopeException : IllegalStateException("Reading account is no longer active")

internal data class CloudBinding(val accountId: String, val remoteProfileId: String) {
    init { validateLocalId(accountId); validateLocalId(remoteProfileId) }
    val scope: String get() = "account:$accountId:$remoteProfileId"
}

internal data class OutboxOperation(
    val opId: String,
    val binding: CloudBinding,
    val collection: LocalCollection,
    val entityKey: String,
    val baseRevision: Long,
    val action: String,
    val value: JsonObject?,
    val sent: Boolean,
    val blocked: Boolean,
)

internal enum class MutationOrigin { LOCAL, REMOTE, MIGRATION }

private val ORDERED_COLLECTIONS = setOf(LocalCollection.GROUP, LocalCollection.GROUP_MEMBER, LocalCollection.LIST, LocalCollection.LIST_MEMBER)
private class AtomicChange<T>(val value: T, val changed: Boolean, val library: Boolean = false,
    val legacyProfile: String? = null, val forgetLegacyProfile: Boolean = false, val trackerReview: Boolean = false,
    val trackerDelivery: Boolean = false, val physicalRestore: Boolean = false)
internal class LibraryMembershipRow(val key: String, val parentId: String, val target: MediaTarget)

/** One transaction owns the local entity, its original sync revision, and the pending intent. */
internal class MediaDatabase(context: Context, name: String = "anilife-media.db") : SQLiteOpenHelper(
    context, name, null, MEDIA_DATABASE_VERSION,
    { throw SQLiteDatabaseCorruptException("Corrupt media database preserved for recovery") },
) {
    private val mutex = Mutex()
    private val _changes = MutableStateFlow(0L)
    val changes = _changes.asStateFlow()
    private val _libraryChanges = MutableStateFlow(0L)
    internal val libraryChanges = _libraryChanges.asStateFlow()
    private val _legacyChanges = MutableStateFlow<Map<String, Long>>(emptyMap())
    internal val legacyChanges = _legacyChanges.asStateFlow()
    private val _registryChanges = MutableStateFlow(0L)
    internal val registryChanges = _registryChanges.asStateFlow()
    private val _trackerReviewChanges = MutableStateFlow(0L)
    internal val trackerReviewChanges = _trackerReviewChanges.asStateFlow()
    private val _trackerDeliveryChanges = MutableStateFlow(0L)
    internal val trackerDeliveryChanges = _trackerDeliveryChanges.asStateFlow()
    private val _physicalProgressChanges = MutableStateFlow(0L)
    internal val physicalProgressChanges = _physicalProgressChanges.asStateFlow()

    init { setWriteAheadLoggingEnabled(true) }

    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        for (collection in LocalCollection.entries) createCollection(db, collection)
        db.execSQL("CREATE TABLE profile_bindings (profile_id TEXT PRIMARY KEY, account_id TEXT NOT NULL, remote_profile_id TEXT NOT NULL, active INTEGER NOT NULL CHECK(active IN (0,1)))")
        db.execSQL("CREATE TABLE sync_outbox (sequence INTEGER PRIMARY KEY AUTOINCREMENT, profile_id TEXT NOT NULL, scope TEXT NOT NULL, account_id TEXT NOT NULL, remote_profile_id TEXT NOT NULL, op_id TEXT NOT NULL UNIQUE, collection TEXT NOT NULL, entity_key TEXT NOT NULL, parent_id TEXT, base_revision INTEGER NOT NULL, action TEXT NOT NULL CHECK(action IN ('upsert','delete')), payload TEXT, sent INTEGER NOT NULL DEFAULT 0, blocked INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX sync_outbox_pending ON sync_outbox(profile_id, scope, sequence)")
        db.execSQL("CREATE TABLE entity_revisions (profile_id TEXT NOT NULL, scope TEXT NOT NULL, collection TEXT NOT NULL, entity_key TEXT NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(profile_id, scope, collection, entity_key))")
        db.execSQL("CREATE TABLE sync_cursors (profile_id TEXT NOT NULL, scope TEXT NOT NULL, cursor TEXT NOT NULL, PRIMARY KEY(profile_id, scope))")
        db.execSQL("CREATE TABLE legacy_sections (profile_id TEXT NOT NULL, scope TEXT NOT NULL, section TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(profile_id, scope, section))")
        db.execSQL("CREATE TABLE migration_state (profile_id TEXT NOT NULL, name TEXT NOT NULL, source_sha256 TEXT NOT NULL, completed_at INTEGER NOT NULL, PRIMARY KEY(profile_id, name))")
        createExtensionTables(db)
        createExtensionInstallationTables(db)
        createTrackerWorkReviewTable(db)
        createNativeRepositoryMetadataTables(db)
        createNativePackageTables(db)
        createNativeRuntimeLeaseTables(db)
        createNativeBrowserProfileTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1 until MEDIA_DATABASE_VERSION && newVersion == MEDIA_DATABASE_VERSION) { "Unsupported media database upgrade $oldVersion to $newVersion" }
        if (oldVersion < 2) createExtensionTables(db)
        if (oldVersion < 3) createExtensionInstallationTables(db)
        if (oldVersion < 4) createCollection(db, LocalCollection.READING_POSITION)
        if (oldVersion < 5) createCollection(db, LocalCollection.READING_DOWNLOAD)
        else if (oldVersion < 6) {
            db.execSQL("ALTER TABLE reading_downloads ADD COLUMN cleanup_pending INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE reading_downloads ADD COLUMN cleanup_attempted_at INTEGER NOT NULL DEFAULT 0")
            createCleanupIndex(db)
        }
        if (oldVersion < 7) createCollection(db, LocalCollection.SOURCE_BINDING)
        val ordered = (if (oldVersion < 8) listOf(LocalCollection.GROUP, LocalCollection.GROUP_MEMBER) else emptyList()) +
            (if (oldVersion < 9) listOf(LocalCollection.LIST, LocalCollection.LIST_MEMBER) else emptyList())
        for (collection in ordered) {
            val columns = db.rawQuery("PRAGMA table_info(${collection.table})", null).use { rows ->
                buildSet { while (rows.moveToNext()) add(rows.getString(rows.getColumnIndexOrThrow("name"))) }
            }
            if ("sort_position" !in columns) db.execSQL("ALTER TABLE ${collection.table} ADD COLUMN sort_position INTEGER NOT NULL DEFAULT 0")
            val legacyOrder = if (collection == LocalCollection.LIST) "profile_id, scope, updated_at DESC, entity_key" else null
            db.query(collection.table, arrayOf("profile_id", "scope", "entity_key", "payload"), null, null, null, null, legacyOrder).use { rows ->
                var listScope: Pair<String, String>? = null; var legacyPosition = 0L
                while (rows.moveToNext()) {
                    val scope = rows.getString(0) to rows.getString(1)
                    if (scope != listScope) { listScope = scope; legacyPosition = 0 }
                    val payload = storageJson.parseToJsonElement(rows.getString(3)).jsonObject
                    val saved = payload["position"]?.jsonPrimitive?.longOrNull
                    val position = saved ?: if (collection == LocalCollection.LIST) legacyPosition else 0
                    db.update(collection.table, ContentValues().apply {
                        put("sort_position", position)
                        // Give old lists stable ranks so renaming cannot change their former display order.
                        if (collection == LocalCollection.LIST && saved == null) put("payload", JsonObject(payload + ("position" to kotlinx.serialization.json.JsonPrimitive(position))).toString())
                    },
                        "profile_id=? AND scope=? AND entity_key=?", arrayOf(rows.getString(0), rows.getString(1), rows.getString(2)))
                    legacyPosition++
                }
            }
            createCollectionOrderIndex(db, collection)
        }
        if (oldVersion < 10) createCollection(db, LocalCollection.ANIME_LOCAL)
        else if (oldVersion < 11) {
            db.execSQL("ALTER TABLE anime_local ADD COLUMN resume_ordinal REAL")
            db.query("anime_local", arrayOf("profile_id", "scope", "entity_key", "payload"), null, null, null, null, null).use { rows ->
                while (rows.moveToNext()) {
                    val row = LocalEntity(LocalCollection.ANIME_LOCAL, storageJson.parseToJsonElement(rows.getString(3)).jsonObject)
                    check(row.key == rows.getString(2)) { "Local anime identity differs" }
                    db.update("anime_local", ContentValues().apply { put("resume_ordinal", resumeOrdinal(row)) },
                        "profile_id=? AND scope=? AND entity_key=?", arrayOf(rows.getString(0), rows.getString(1), rows.getString(2)))
                }
            }
            createAnimeResumeIndex(db)
        }
        if (oldVersion < 12) createTrackerWorkReviewTable(db)
        if (oldVersion < 13) createNativeRepositoryMetadataTables(db)
        if (oldVersion < 14) createNativePackageTables(db)
        if (oldVersion < 15) createNativeRuntimeLeaseTables(db)
        if (oldVersion < 16) createNativeBrowserProfileTable(db)
    }

    private fun createNativeBrowserProfileTable(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_browser_profiles (name TEXT NOT NULL PRIMARY KEY CHECK(length(name) BETWEEN 1 AND 128), profile_id TEXT NOT NULL CHECK(length(profile_id) BETWEEN 1 AND 128), package_key TEXT NOT NULL CHECK(length(package_key)=64))")
        db.execSQL("CREATE INDEX IF NOT EXISTS extension_native_browser_owner ON extension_native_browser_profiles(profile_id,package_key,name)")
    }

    /** Device-local derived-code lifetime across processes; never credentials or a code grant. */
    private fun createNativeRuntimeLeaseTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_runtime_leases (nonce TEXT NOT NULL PRIMARY KEY CHECK(length(nonce)=36), package_key TEXT NOT NULL CHECK(length(package_key)=64), artifact_sha256 TEXT NOT NULL CHECK(length(artifact_sha256)=64), artifact_bytes INTEGER NOT NULL CHECK(artifact_bytes BETWEEN 1 AND 67108864), host TEXT NOT NULL CHECK(length(host) BETWEEN 1 AND 256), abi TEXT NOT NULL CHECK(length(abi) BETWEEN 1 AND 64), instance TEXT NOT NULL CHECK(length(instance)=36), created_at INTEGER NOT NULL CHECK(created_at BETWEEN 1 AND 9007199254740991), payload TEXT NOT NULL CHECK(length(payload) BETWEEN 1 AND 8192), payload_sha256 TEXT NOT NULL CHECK(length(payload_sha256)=64))")
        db.execSQL("CREATE INDEX IF NOT EXISTS extension_native_runtime_artifact ON extension_native_runtime_leases(artifact_sha256,nonce)")
    }

    private fun createNativePackageTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_packages (package_key TEXT NOT NULL PRIMARY KEY, base_url TEXT NOT NULL, native_id TEXT NOT NULL, active INTEGER NOT NULL CHECK(active IN (0,1)), lifecycle INTEGER NOT NULL CHECK(lifecycle BETWEEN 1 AND 9007199254740991), current_sha256 TEXT, previous_sha256 TEXT)")
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_code_snapshots (package_key TEXT NOT NULL, code_sha256 TEXT NOT NULL, artifact_sha256 TEXT NOT NULL, artifact_bytes INTEGER NOT NULL CHECK(artifact_bytes BETWEEN 1 AND 67108864), payload TEXT NOT NULL CHECK(length(payload) BETWEEN 1 AND 65536), PRIMARY KEY(package_key,code_sha256))")
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_profile_bindings (profile_id TEXT NOT NULL, package_key TEXT NOT NULL, revision INTEGER NOT NULL CHECK(revision BETWEEN 1 AND 9007199254740991), code_sha256 TEXT NOT NULL, configuration_revision INTEGER NOT NULL CHECK(configuration_revision BETWEEN 0 AND 9007199254740991), source_hashes TEXT NOT NULL CHECK(length(source_hashes) BETWEEN 2 AND 32768), payload_sha256 TEXT NOT NULL, PRIMARY KEY(profile_id,package_key), FOREIGN KEY(package_key) REFERENCES extension_native_packages(package_key))")
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_children (profile_id TEXT NOT NULL, owner_key TEXT NOT NULL, package_key TEXT NOT NULL, binding_revision INTEGER NOT NULL CHECK(binding_revision BETWEEN 1 AND 9007199254740991), identity TEXT NOT NULL, display_name TEXT NOT NULL, payload TEXT NOT NULL CHECK(length(payload) BETWEEN 1 AND 8192), payload_sha256 TEXT NOT NULL, PRIMARY KEY(profile_id,owner_key), FOREIGN KEY(package_key) REFERENCES extension_native_packages(package_key))")
        db.execSQL("CREATE INDEX IF NOT EXISTS extension_native_child_package ON extension_native_children(package_key,profile_id,binding_revision)")
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_code_grants (profile_id TEXT NOT NULL, package_key TEXT NOT NULL, code_sha256 TEXT NOT NULL, approved_at INTEGER NOT NULL CHECK(approved_at BETWEEN 1 AND 9007199254740991), PRIMARY KEY(profile_id,package_key,code_sha256), FOREIGN KEY(package_key) REFERENCES extension_native_packages(package_key))")
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_pending_approvals (nonce TEXT NOT NULL PRIMARY KEY, profile_id TEXT NOT NULL, package_key TEXT NOT NULL, code_sha256 TEXT NOT NULL, artifact_sha256 TEXT NOT NULL, artifact_bytes INTEGER NOT NULL CHECK(artifact_bytes BETWEEN 1 AND 67108864), expires_at INTEGER NOT NULL CHECK(expires_at BETWEEN 1 AND 9007199254740991), payload TEXT NOT NULL CHECK(length(payload) BETWEEN 1 AND 65536), payload_sha256 TEXT NOT NULL)")
    }

    /** Device-local unverified inventory only; no code grants, media entities or cloud outbox. */
    private fun createNativeRepositoryMetadataTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_repositories (base_url TEXT NOT NULL PRIMARY KEY, format TEXT NOT NULL CHECK(length(format) BETWEEN 1 AND 32), active INTEGER NOT NULL CHECK(active IN (0,1)), lifecycle INTEGER NOT NULL CHECK(lifecycle BETWEEN 1 AND 9007199254740991), catalog_revision INTEGER NOT NULL CHECK(catalog_revision BETWEEN 1 AND 9007199254740991), refreshed_at INTEGER NOT NULL CHECK(refreshed_at BETWEEN 1 AND 9007199254740991), refresh_failed INTEGER NOT NULL DEFAULT 0 CHECK(refresh_failed IN (0,1)), payload TEXT NOT NULL CHECK(length(payload) BETWEEN 1 AND 65536), payload_sha256 TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_lists (base_url TEXT NOT NULL, list_url TEXT NOT NULL, revision INTEGER NOT NULL CHECK(revision BETWEEN 0 AND 9007199254740991), refreshed_at INTEGER NOT NULL CHECK(refreshed_at BETWEEN 0 AND 9007199254740991), refresh_failed INTEGER NOT NULL DEFAULT 0 CHECK(refresh_failed IN (0,1)), PRIMARY KEY(base_url,list_url), FOREIGN KEY(base_url) REFERENCES extension_native_repositories(base_url) ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE IF NOT EXISTS extension_native_offers (base_url TEXT NOT NULL, list_url TEXT NOT NULL, offer_key TEXT NOT NULL, package_key TEXT NOT NULL, display_name TEXT NOT NULL, payload TEXT NOT NULL CHECK(length(payload) BETWEEN 1 AND 32768), payload_sha256 TEXT NOT NULL, byte_count INTEGER NOT NULL CHECK(byte_count BETWEEN 1 AND 32768), PRIMARY KEY(base_url,list_url,offer_key), FOREIGN KEY(base_url,list_url) REFERENCES extension_native_lists(base_url,list_url) ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX IF NOT EXISTS extension_native_offer_packages ON extension_native_offers(base_url,package_key,offer_key)")
        db.execSQL("CREATE INDEX IF NOT EXISTS extension_native_offer_names ON extension_native_offers(display_name COLLATE NOCASE,offer_key)")
    }

    private fun createCollection(db: SQLiteDatabase, collection: LocalCollection) {
        val parent = when (collection) {
            LocalCollection.LIST_MEMBER, LocalCollection.ANIME_LOCAL -> "custom_lists"
            LocalCollection.GROUP_MEMBER -> "groups"
            else -> null
        }
        val foreign = parent?.let { ", FOREIGN KEY(profile_id, scope, parent_id) REFERENCES $it(profile_id, scope, entity_key) ON DELETE CASCADE" }.orEmpty()
        val readingDownload = if (collection == LocalCollection.READING_DOWNLOAD) ", created_at INTEGER NOT NULL, download_status TEXT NOT NULL, is_adult INTEGER, cleanup_pending INTEGER NOT NULL DEFAULT 1, cleanup_attempted_at INTEGER NOT NULL DEFAULT 0" else ""
        val groupOrder = if (collection in ORDERED_COLLECTIONS) ", sort_position INTEGER NOT NULL DEFAULT 0" else ""
        val resume = if (collection == LocalCollection.ANIME_LOCAL) ", resume_ordinal REAL" else ""
        db.execSQL("CREATE TABLE ${collection.table} (profile_id TEXT NOT NULL, scope TEXT NOT NULL, entity_key TEXT NOT NULL, kind TEXT, media_key TEXT, parent_id TEXT, payload TEXT NOT NULL, updated_at INTEGER NOT NULL$readingDownload$groupOrder$resume, PRIMARY KEY(profile_id, scope, entity_key)$foreign)")
        db.execSQL("CREATE INDEX ${collection.table}_media ON ${collection.table}(profile_id, scope, kind, media_key)")
        if (groupOrder.isNotEmpty()) createCollectionOrderIndex(db, collection)
        if (collection == LocalCollection.ANIME_LOCAL) createAnimeResumeIndex(db)
        if (collection == LocalCollection.READING_DOWNLOAD) {
            db.execSQL("CREATE INDEX reading_downloads_date ON reading_downloads(profile_id, scope, created_at DESC, entity_key)")
            db.execSQL("CREATE INDEX reading_downloads_status ON reading_downloads(profile_id, scope, download_status, kind)")
            createCleanupIndex(db)
        }
    }

    private fun createCollectionOrderIndex(db: SQLiteDatabase, collection: LocalCollection) {
        val parent = if (collection in setOf(LocalCollection.GROUP_MEMBER, LocalCollection.LIST_MEMBER)) "parent_id, " else ""
        val legacyOrder = if (collection == LocalCollection.LIST) ", updated_at DESC" else ""
        db.execSQL("CREATE INDEX IF NOT EXISTS ${collection.table}_order ON ${collection.table}(profile_id, scope, ${parent}sort_position$legacyOrder, entity_key)")
    }

    private fun resumeOrdinal(row: LocalEntity): Double? = row.value["resumeKey"]?.jsonPrimitive?.contentOrNull?.toDouble()

    private fun createAnimeResumeIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX anime_local_resume ON anime_local(profile_id, scope, kind, media_key, resume_ordinal DESC, entity_key)")
    }

    private fun createCleanupIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX reading_downloads_cleanup ON reading_downloads(profile_id, scope, download_status, cleanup_pending, cleanup_attempted_at, created_at, entity_key)")
    }

    private fun createExtensionTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE extension_repositories (base_url TEXT PRIMARY KEY, trust_json TEXT NOT NULL, manifest_name TEXT NOT NULL, custom_name TEXT, active INTEGER NOT NULL CHECK(active IN (0,1)), lifecycle INTEGER NOT NULL, last_synced_at INTEGER NOT NULL, envelope_sha256 TEXT, state_sha256 TEXT)")
        // Signed envelopes/high-water can exceed CursorWindow's per-row limit on old TVs.
        db.execSQL("CREATE TABLE extension_cache (base_url TEXT NOT NULL, kind TEXT NOT NULL CHECK(kind IN ('envelope','state')), part INTEGER NOT NULL CHECK(part >= 0 AND part < 64), bytes BLOB NOT NULL CHECK(length(bytes) BETWEEN 1 AND 65536), PRIMARY KEY(base_url,kind,part), FOREIGN KEY(base_url) REFERENCES extension_repositories(base_url) ON DELETE CASCADE)")
    }

    private fun createExtensionInstallationTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE extension_source_aliases (offer_key TEXT NOT NULL PRIMARY KEY, owner_key TEXT NOT NULL, review_sha256 TEXT NOT NULL, review_json TEXT NOT NULL CHECK(length(review_json) BETWEEN 1 AND 32768))")
        db.execSQL("CREATE TABLE extension_installations (owner_key TEXT NOT NULL PRIMARY KEY, base_url TEXT NOT NULL, identity TEXT NOT NULL, name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 128), version TEXT NOT NULL CHECK(length(version) BETWEEN 1 AND 64), version_code INTEGER NOT NULL CHECK(version_code BETWEEN 1 AND 9007199254740991), entry_sha256 TEXT NOT NULL, lifecycle INTEGER NOT NULL CHECK(lifecycle BETWEEN 1 AND 9007199254740991), active INTEGER NOT NULL CHECK(active IN (0,1)), previous_entry_sha256 TEXT, CHECK(active=1 OR previous_entry_sha256 IS NULL), FOREIGN KEY(base_url) REFERENCES extension_repositories(base_url))")
        db.execSQL("CREATE TABLE extension_artifacts (sha256 TEXT NOT NULL PRIMARY KEY, byte_count INTEGER NOT NULL CHECK(byte_count BETWEEN 1 AND 2097152))")
        db.execSQL("CREATE TABLE extension_artifact_chunks (sha256 TEXT NOT NULL, part INTEGER NOT NULL CHECK(part>=0 AND part<32), bytes BLOB NOT NULL CHECK(length(bytes) BETWEEN 1 AND 65536), PRIMARY KEY(sha256,part), FOREIGN KEY(sha256) REFERENCES extension_artifacts(sha256) ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE extension_package_snapshots (owner_key TEXT NOT NULL, entry_sha256 TEXT NOT NULL, envelope_sha256 TEXT NOT NULL, base_url TEXT NOT NULL, identity TEXT NOT NULL, code_sha256 TEXT NOT NULL, licence_sha256 TEXT NOT NULL, provenance_sha256 TEXT NOT NULL, PRIMARY KEY(owner_key,entry_sha256), FOREIGN KEY(owner_key) REFERENCES extension_installations(owner_key) ON DELETE CASCADE, FOREIGN KEY(base_url) REFERENCES extension_repositories(base_url), FOREIGN KEY(envelope_sha256) REFERENCES extension_artifacts(sha256), FOREIGN KEY(code_sha256) REFERENCES extension_artifacts(sha256), FOREIGN KEY(licence_sha256) REFERENCES extension_artifacts(sha256), FOREIGN KEY(provenance_sha256) REFERENCES extension_artifacts(sha256))")
    }

    suspend fun <T> transaction(
        profileId: String,
        origin: MutationOrigin = MutationOrigin.LOCAL,
        expectedBinding: CloudBinding? = null,
        block: Transaction.() -> T,
    ): T {
        validateLocalId(profileId)
        return atomic { db ->
            val tx = Transaction(db, profileId, origin, expectedBinding)
            val value = tx.block()
            AtomicChange(value, tx.changed, tx.libraryChanged, profileId.takeIf { tx.legacyChanged },
                trackerReview = tx.trackerReviewChanged, trackerDelivery = tx.trackerDeliveryChanged, physicalRestore = tx.physicalRestoreChanged)
        }
    }

    suspend fun accountScope(profileId: String): AccountScope = transaction(profileId) { accountScope() }

    /** Capture every historical byte owner BEFORE deleting the rows that identify it. */
    internal suspend fun profileStorageScopes(profileId: String, activeProfile: () -> String?): Set<String> {
        validateLocalId(profileId)
        return atomic { db ->
            check((activeProfile() ?: "default") != profileId) { "Switch away before removing this profile" }
            val scopes = profileScopes(db, profileId)
            check((activeProfile() ?: "default") != profileId) { "Profile became active" }
            AtomicChange(scopes, false)
        }
    }

    /** The caller retains its removal journal until private bytes/files and this purge finish. */
    internal suspend fun purgeInactiveProfile(profileId: String, recordedScopes: Set<String>, activeProfile: () -> String?): Int {
        validateLocalId(profileId)
        recordedScopes.forEach { profileStorageAccount(profileId, it) }
        return atomic(registryWrite = true) { db ->
            check((activeProfile() ?: "default") != profileId) { "Switch away before removing this profile" }
            check(recordedScopes.containsAll(profileScopes(db, profileId))) { "Profile ownership changed; capture cleanup ownership again" }
            db.rawQuery("SELECT COUNT(*) FROM extension_native_browser_profiles WHERE profile_id=?", arrayOf(profileId)).use {
                it.moveToFirst(); check(it.getInt(0) == 0) { "Native browser cleanup is unfinished" }
            }
            var removed = 0
            // All scopes, including device-local settings, claimed outbox and immutable recovery.
            for (collection in LocalCollection.entries) removed += db.delete(collection.table, "profile_id=?", arrayOf(profileId))
            for (table in listOf("sync_outbox", "entity_revisions", "sync_cursors", "legacy_sections", "migration_state", "profile_bindings")) {
                removed += db.delete(table, "profile_id=?", arrayOf(profileId))
            }
            check((activeProfile() ?: "default") != profileId) { "Profile became active" }
            val reviewRemoved = db.delete("tracker_work_review", "profile_id=?", arrayOf(profileId))
            var nativeRemoved = 0
            for (table in listOf("extension_native_children", "extension_native_profile_bindings", "extension_native_code_grants", "extension_native_pending_approvals"))
                nativeRemoved += db.delete(table, "profile_id=?", arrayOf(profileId))
            AtomicChange(removed + reviewRemoved + nativeRemoved, removed > 0 || nativeRemoved > 0, removed > 0, profileId,
                forgetLegacyProfile = true, trackerReview = reviewRemoved > 0, trackerDelivery = removed > 0)
        }
    }

    private fun profileScopes(db: SQLiteDatabase, profileId: String): Set<String> = linkedSetOf(GUEST, LOCAL_PROFILE).apply {
        for (table in LocalCollection.entries.map { it.table } + listOf("sync_outbox", "entity_revisions", "sync_cursors", "legacy_sections")) {
            db.query(true, table, arrayOf("scope"), "profile_id=?", arrayOf(profileId), null, null, null, null).use { rows ->
                while (rows.moveToNext()) add(rows.getString(0))
            }
        }
        db.query("profile_bindings", arrayOf("account_id", "remote_profile_id"), "profile_id=?", arrayOf(profileId), null, null, null).use { rows ->
            while (rows.moveToNext()) add(CloudBinding(rows.getString(0), rows.getString(1)).scope)
        }
        forEach { profileStorageAccount(profileId, it) }
    }

    /** Device-local source authority/cache never enters a profile's cloud outbox. */
    internal suspend fun <T> registryTransaction(write: Boolean = false, block: SQLiteDatabase.() -> T): T =
        atomic(registryWrite = write) { db -> AtomicChange(db.block(), write) }

    /** Browser crash-cleanup metadata is device-local cache ownership, not execution authority. */
    internal suspend fun <T> nativeBrowserCacheTransaction(block: SQLiteDatabase.() -> T): T =
        atomic { db -> AtomicChange(db.block(), false) }

    /** Recovery receipts are device-local, not library, cloud or extension-registry mutations. */
    internal suspend fun <T> trackerReviewTransaction(block: SQLiteDatabase.() -> TrackerReviewChange<T>): T =
        atomic { db -> block(db).let { AtomicChange(it.value, false, trackerReview = it.changed) } }

    private suspend fun <T> atomic(registryWrite: Boolean = false, block: (SQLiteDatabase) -> AtomicChange<T>): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            val db = writableDatabase
            db.beginTransaction()
            var committed = false
            var changed = false
            var libraryChanged = false
            var legacyProfile: String? = null
            var forgetLegacyProfile = false
            var trackerReviewChanged = false
            var trackerDeliveryChanged = false
            var physicalRestoreChanged = false
            var failure: Throwable? = null
            try {
                val result = block(db)
                changed = result.changed
                libraryChanged = result.library
                legacyProfile = result.legacyProfile
                forgetLegacyProfile = result.forgetLegacyProfile
                trackerReviewChanged = result.trackerReview
                trackerDeliveryChanged = result.trackerDelivery
                physicalRestoreChanged = result.physicalRestore
                db.setTransactionSuccessful()
                committed = true
                result.value
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    db.endTransaction()
                } catch (cleanup: Throwable) {
                    // SQLITE_FULL can already have rolled back the native transaction.
                    if (failure == null) throw cleanup else failure.addSuppressed(cleanup)
                }
                if (committed && changed) {
                    _changes.value += 1
                    if (libraryChanged) _libraryChanges.value += 1
                    legacyProfile?.let { id ->
                        _legacyChanges.value = if (forgetLegacyProfile) _legacyChanges.value - id
                        else _legacyChanges.value + (id to ((_legacyChanges.value[id] ?: 0L) + 1L))
                    }
                    if (registryWrite) _registryChanges.value += 1
                }
                if (committed && trackerReviewChanged) _trackerReviewChanges.value += 1
                if (committed && trackerDeliveryChanged) _trackerDeliveryChanges.value += 1
                if (committed && physicalRestoreChanged) _physicalProgressChanges.value += 1
            }
        }
    }

    inner class Transaction internal constructor(
        private val db: SQLiteDatabase,
        private val profile: String,
        private val origin: MutationOrigin,
        expectedBinding: CloudBinding?,
    ) {
        internal var changed = false
        internal var libraryChanged = false
        internal var legacyChanged = false
        internal var trackerDeliveryChanged = false
        internal var trackerReviewChanged = false
        internal var physicalRestoreChanged = false

        internal fun transferTrackerWork(expected: TrackerWorkReview): Boolean {
            requireLocalMutation()
            require(expected.receipt.profile == null || expected.receipt.profile == profile)
            return db.settleTrackerWork(expected, TrackerWorkReason.TRANSFERRED).also { if (it) trackerReviewChanged = true }
        }
        internal val legacyRevision: Long get() = this@MediaDatabase.legacyChanges.value[profile] ?: 0L

        private fun affectsLegacyView(entity: LocalEntity): Boolean = when (entity.collection) {
            LocalCollection.ANIME_LOCAL -> entity.value["role"]?.jsonPrimitive?.content in LEGACY_VIEW_ROLES
            LocalCollection.LIBRARY, LocalCollection.PROGRESS -> entity.ref?.legacyFacadeIdOrNull() != null
            LocalCollection.LIST, LocalCollection.LIST_MEMBER -> true
            else -> false
        }

        private fun affectsTrackerDelivery(entity: LocalEntity): Boolean = entity.collection == LocalCollection.ANIME_LOCAL &&
            entity.value["role"]?.jsonPrimitive?.content in setOf("progress-event", "progress-delivery", "tracker-intent")

        private fun affectsLibraryCounts(entity: LocalEntity, previous: LocalEntity?): Boolean = when (entity.collection) {
            LocalCollection.LIST, LocalCollection.LIST_MEMBER -> true
            LocalCollection.LOCAL_SETTING -> entity.key.startsWith("listKinds-")
            LocalCollection.LIBRARY -> previous == null || listOf("ref", "title", "isAdult", "status").any { previous.value[it] != entity.value[it] } ||
                listOf("savedAt", "watchedAt").any { (previous.value[it]?.jsonPrimitive?.longOrNull != null) != (entity.value[it]?.jsonPrimitive?.longOrNull != null) }
            else -> false
        }
        private var binding = readBinding(db, profile)
        private var scope = if (origin == MutationOrigin.MIGRATION) GUEST else binding?.scope ?: GUEST

        init {
            if (expectedBinding != null) check(binding == expectedBinding) { "Cloud profile is no longer active" }
            if (origin == MutationOrigin.REMOTE) require(expectedBinding != null)
        }

        fun accountScope() = AccountScope(profile, binding)
        internal val revision: Long get() = this@MediaDatabase.changes.value
        internal fun requireLocalMutation() { check(origin == MutationOrigin.LOCAL) { "This action requires a local transaction" } }
        fun requireAccountScope(expected: AccountScope) {
            if (accountScope() != expected) throw StaleAccountScopeException()
        }

        fun entities(collection: LocalCollection, kind: MediaKind? = null, limit: Int = 250, offset: Int = 0): List<LocalEntity> {
            require(limit in 1..1000 && offset >= 0)
            val args = mutableListOf(profile, scopeFor(collection)).apply { if (kind != null) add(kind.name) }
            return db.query(collection.table, arrayOf("payload"), "profile_id=? AND scope=?" + (if (kind == null) "" else " AND kind=?"),
                args.toTypedArray(), null, null, "updated_at DESC, entity_key", "$offset,$limit").use { rows ->
                buildList { while (rows.moveToNext()) add(LocalEntity(collection, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
            }
        }

        fun entity(collection: LocalCollection, key: String): LocalEntity? = db.query(collection.table,
            arrayOf("payload"), "profile_id=? AND scope=? AND entity_key=?", arrayOf(profile, scopeFor(collection), key), null, null, null).use {
            if (it.moveToFirst()) LocalEntity(collection, storageJson.parseToJsonElement(it.getString(0)).jsonObject) else null
        }

        /** Use the title index rather than looking up every episode of a long-running series. */
        fun forEachMoviePosition(ref: MediaRef, read: (JsonObject) -> Unit) {
            require(ref.kind == MediaKind.MOVIE || ref.kind == MediaKind.TV)
            val collection = LocalCollection.PROGRESS
            db.query(collection.table, arrayOf("payload"),
                "profile_id=? AND scope=? AND kind=? AND media_key=?",
                arrayOf(profile, scopeFor(collection), ref.kind.name, ref.mediaKey), null, null,
                "updated_at DESC, entity_key").use { rows ->
                while (rows.moveToNext()) read(storageJson.parseToJsonElement(rows.getString(0)).jsonObject)
            }
        }

        fun animeLocalRows(after: String?, limit: Int = 1000): List<LocalEntity> {
            require(limit in 1..1000 && (after == null || after.length in 1..512))
            return db.query("anime_local", arrayOf("payload"), "profile_id=? AND scope=?" + (if (after == null) "" else " AND entity_key>?"),
                listOfNotNull(profile, scope, after).toTypedArray(), null, null, "entity_key", limit.toString()).use { rows ->
                buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.ANIME_LOCAL, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
            }
        }

        fun animeUnitRows(ref: MediaRef, after: String? = null): List<LocalEntity> {
            require(ref.kind == MediaKind.ANIME && (after == null || after.length in 1..512))
            return db.query("anime_local", arrayOf("payload"),
                "profile_id=? AND scope=? AND kind=? AND media_key=? AND entity_key LIKE 'unit:%' AND entity_key>?",
                arrayOf(profile, scope, ref.kind.name, ref.mediaKey, after.orEmpty()), null, null, "entity_key", "1000").use { rows ->
                buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.ANIME_LOCAL, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
            }
        }

        /** Indexed key range for one private queue role; never scans the whole library. */
        fun animeLocalRoleRows(role: String, after: String? = null, limit: Int = 1000): List<LocalEntity> {
            require(role.matches(Regex("[a-z-]{1,40}")) && limit in 1..1000)
            val lower = "$role:"; val upper = "$role;"
            require(after == null || after.length in 1..512 && after >= lower && after < upper)
            return db.query("anime_local", arrayOf("payload"),
                "profile_id=? AND scope=? AND entity_key>=? AND entity_key<?" + (if (after == null) "" else " AND entity_key>?"),
                listOfNotNull(profile, scope, lower, upper, after).toTypedArray(), null, null, "entity_key", limit.toString()).use { rows ->
                buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.ANIME_LOCAL, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
            }
        }

        fun hasLegacyListAlias(parent: String): Boolean {
            validateLocalId(parent)
            return db.query("anime_local", arrayOf("entity_key"),
                "profile_id=? AND scope=? AND parent_id=? AND entity_key LIKE 'list-alias:%'",
                arrayOf(profile, scope, parent), null, null, null, "1").use { it.moveToFirst() }
        }

        fun animeResumeRows(ref: MediaRef, offset: Int = 0, limit: Int = 1000): List<LocalEntity> {
            require(ref.kind == MediaKind.ANIME && offset >= 0 && limit in 1..1000)
            return db.query("anime_local", arrayOf("payload"),
                "profile_id=? AND scope=? AND kind=? AND media_key=? AND resume_ordinal IS NOT NULL",
                arrayOf(profile, scope, ref.kind.name, ref.mediaKey), null, null, "resume_ordinal DESC, entity_key", "$offset,$limit").use { rows ->
                buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.ANIME_LOCAL, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
            }
        }

        fun orderedGroups(parentId: String? = null, limit: Int = 100, offset: Int = 0): List<LocalEntity> =
            orderedCollection(if (parentId == null) LocalCollection.GROUP else LocalCollection.GROUP_MEMBER, parentId, limit, offset)

        fun orderedLists(parentId: String? = null, limit: Int = 100, offset: Int = 0): List<LocalEntity> =
            orderedCollection(if (parentId == null) LocalCollection.LIST else LocalCollection.LIST_MEMBER, parentId, limit, offset)

        private fun orderedCollection(collection: LocalCollection, parentId: String?, limit: Int, offset: Int): List<LocalEntity> {
            require(limit in 1..1000 && offset >= 0)
            parentId?.let(::validateLocalId)
            val parent = if (parentId == null) "" else " AND parent_id=?"
            val args = listOfNotNull(profile, scope, parentId).toTypedArray()
            val legacyOrder = if (collection == LocalCollection.LIST) ", updated_at DESC" else ""
            return db.query(collection.table, arrayOf("payload"), "profile_id=? AND scope=?$parent", args, null, null,
                "sort_position$legacyOrder, entity_key", "$offset,$limit").use { rows ->
                buildList { while (rows.moveToNext()) add(LocalEntity(collection, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
            }
        }

        fun groupsContaining(ref: com.anilili.data.model.MediaRef): List<LocalEntity> = db.query("group_memberships", arrayOf("payload"),
            "profile_id=? AND scope=? AND kind=? AND media_key=?", arrayOf(profile, scope, ref.kind.name, ref.mediaKey), null, null, "parent_id").use { rows ->
            buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.GROUP_MEMBER, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
        }

        fun listsContaining(ref: com.anilili.data.model.MediaRef): List<LocalEntity> = db.query("list_memberships", arrayOf("payload"),
            "profile_id=? AND scope=? AND kind=? AND media_key=?", arrayOf(profile, scope, ref.kind.name, ref.mediaKey), null, null, "parent_id").use { rows ->
            buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.LIST_MEMBER, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
        }

        fun listMemberCount(parentId: String): Long {
            validateLocalId(parentId)
            return db.rawQuery("SELECT COUNT(*) FROM list_memberships WHERE profile_id=? AND scope=? AND parent_id=?",
                arrayOf(profile, scope, parentId)).use { rows -> check(rows.moveToFirst()); rows.getLong(0) }
        }

        fun libraryCountRows(after: String?, limit: Int = 100): List<LocalEntity> {
            require(limit in 1..1000 && (after == null || after.length in 1..512))
            return db.query("library_items", arrayOf("entity_key", "payload"), "profile_id=? AND scope=?" + (if (after == null) "" else " AND entity_key>?"),
                listOfNotNull(profile, scope, after).toTypedArray(), null, null, "entity_key", limit.toString()).use { rows ->
                buildList { while (rows.moveToNext()) {
                    val entity = LocalEntity(LocalCollection.LIBRARY, storageJson.parseToJsonElement(rows.getString(1)).jsonObject)
                    check(entity.key == rows.getString(0)); add(entity)
                } }
            }
        }

        fun listCountMembershipRows(after: String?, limit: Int = 1000): List<LibraryMembershipRow> {
            require(limit in 1..1000 && (after == null || after.length in 1..512))
            return db.query("list_memberships", arrayOf("entity_key", "parent_id", "kind", "media_key"),
                "profile_id=? AND scope=?" + (if (after == null) "" else " AND entity_key>?"), listOfNotNull(profile, scope, after).toTypedArray(),
                null, null, "entity_key", limit.toString()).use { rows ->
                buildList { while (rows.moveToNext()) {
                    val parent = rows.getString(1).also(::validateLocalId)
                    val target = MediaTarget(MediaKind.valueOf(rows.getString(2)), rows.getString(3))
                    check(rows.getString(0) == "$parent:${target.kind}:${target.mediaKey}")
                    add(LibraryMembershipRow(rows.getString(0), parent, target))
                } }
            }
        }

        fun readingDownloads(limit: Int, offset: Int = 0, status: ReadingDownloadStatus? = null, hideAdult: Boolean = false, oldestFirst: Boolean = false): List<LocalEntity> {
            require(limit in 1..1000 && offset >= 0)
            val args = mutableListOf(profile, scope)
            val filter = status?.let { args.add(storageJson.encodeToJsonElement(ReadingDownloadStatus.serializer(), it).jsonPrimitive.content); " AND download_status=?" }.orEmpty()
            val ageFilter = if (hideAdult) " AND (is_adult IS NULL OR is_adult=0)" else ""
            return db.query("reading_downloads", arrayOf("payload"), "profile_id=? AND scope=?$filter$ageFilter", args.toTypedArray(),
                null, null, "created_at ${if (oldestFirst) "ASC" else "DESC"}, entity_key", "$offset,$limit").use { rows ->
                buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.READING_DOWNLOAD, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
            }
        }

        fun readingDownloadCount(kind: MediaKind? = null, status: ReadingDownloadStatus? = null, hideAdult: Boolean = false): Long {
            val args = mutableListOf(profile, scope)
            val kindFilter = kind?.let { args.add(it.name); " AND kind=?" }.orEmpty()
            val stateFilter = status?.let { args.add(storageJson.encodeToJsonElement(ReadingDownloadStatus.serializer(), it).jsonPrimitive.content); " AND download_status=?" }.orEmpty()
            val ageFilter = if (hideAdult) " AND (is_adult IS NULL OR is_adult=0)" else ""
            return db.rawQuery("SELECT COUNT(*) FROM reading_downloads WHERE profile_id=? AND scope=?$kindFilter$stateFilter$ageFilter", args.toTypedArray())
                .use { it.moveToFirst(); it.getLong(0) }
        }

        fun pendingReadingCleanup(): List<LocalEntity> = db.query("reading_downloads", arrayOf("payload"),
            "profile_id=? AND scope=? AND download_status='done' AND cleanup_pending=1", arrayOf(profile, scope), null, null,
            "cleanup_attempted_at, created_at, entity_key", "100").use { rows ->
            buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.READING_DOWNLOAD, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
        }

        fun readingDownloadSiblings(record: com.anilili.data.model.ReadingDownload, hideAdult: Boolean): List<LocalEntity> {
            val group = requireNotNull(record.groupId)
            val age = if (hideAdult) " AND (is_adult IS NULL OR is_adult=0)" else ""
            return db.query("reading_downloads", arrayOf("payload"),
                "profile_id=? AND scope=? AND kind=? AND media_key=? AND download_status=?$age",
                arrayOf(profile, scope, record.ref.kind.name, record.ref.mediaKey, "done"), null, null, "created_at, entity_key").use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        val value = storageJson.parseToJsonElement(rows.getString(0)).jsonObject
                        if (value["groupId"]?.jsonPrimitive?.content == group) {
                            check(size < 20_000)
                            add(LocalEntity(LocalCollection.READING_DOWNLOAD, value))
                        }
                    }
                }
            }
        }

        fun readingDownloadsForUnit(ref: com.anilili.data.model.MediaRef, unitId: String, hideAdult: Boolean): List<LocalEntity> {
            com.anilili.data.model.MediaUnitRef(ref.target, unitId)
            // shortcut: scan at most 20,000 chapters of this title; add a unit index for larger offline libraries.
            val age = if (hideAdult) " AND (is_adult IS NULL OR is_adult=0)" else ""
            return db.query("reading_downloads", arrayOf("payload"),
                "profile_id=? AND scope=? AND kind=? AND media_key=? AND download_status=?$age",
                arrayOf(profile, scope, ref.kind.name, ref.mediaKey, "done"), null, null, "created_at DESC, entity_key", "20001").use { rows ->
                buildList {
                    var scanned = 0
                    while (rows.moveToNext()) {
                        check(++scanned <= 20_000)
                        val value = storageJson.parseToJsonElement(rows.getString(0)).jsonObject
                        if (value["unitId"]?.jsonPrimitive?.content == unitId) {
                            add(LocalEntity(LocalCollection.READING_DOWNLOAD, value))
                            if (size == 2) break
                        }
                    }
                }
            }
        }

        fun readingDownloadsByIds(ids: List<String>): List<LocalEntity> {
            require(ids.size <= 20_000 && ids.all(com.anilili.data.model.READING_DOWNLOAD_HASH::matches))
            return ids.chunked(500).flatMap { batch ->
                val placeholders = batch.joinToString(",") { "?" }
                db.query("reading_downloads", arrayOf("payload"), "profile_id=? AND scope=? AND entity_key IN ($placeholders)",
                    (listOf(profile, scope) + batch).toTypedArray(), null, null, null).use { rows ->
                    buildList { while (rows.moveToNext()) add(LocalEntity(LocalCollection.READING_DOWNLOAD, storageJson.parseToJsonElement(rows.getString(0)).jsonObject)) }
                }
            }
        }

        fun put(entity: LocalEntity): Boolean {
            if (origin == MutationOrigin.REMOTE) require(entity.collection.portable)
            val previous = this.entity(entity.collection, entity.key)
            if (previous == entity) return false
            requireNoRemoteOverwrite(entity.collection, entity.key)
            val row = ContentValues().apply {
                put("profile_id", profile); put("scope", scopeFor(entity.collection)); put("entity_key", entity.key)
                put("kind", entity.ref?.kind?.name); put("media_key", entity.ref?.mediaKey); put("parent_id", entity.parentId)
                put("payload", entity.value.toString()); put("updated_at", System.currentTimeMillis())
                if (entity.collection in ORDERED_COLLECTIONS) put("sort_position", entity.value["position"]?.jsonPrimitive?.longOrNull ?: 0)
                if (entity.collection == LocalCollection.ANIME_LOCAL) put("resume_ordinal", resumeOrdinal(entity))
                if (entity.collection == LocalCollection.READING_DOWNLOAD) {
                    put("created_at", entity.value.getValue("createdAt").jsonPrimitive.long)
                    put("download_status", entity.value.getValue("status").jsonPrimitive.content)
                    put("cleanup_pending", if (entity.value["cleanupPending"]?.jsonPrimitive?.booleanOrNull != false) 1 else 0)
                    put("cleanup_attempted_at", entity.value["cleanupAttemptedAt"]?.jsonPrimitive?.long ?: 0L)
                    entity.value["isAdult"]?.jsonPrimitive?.booleanOrNull?.let { put("is_adult", if (it) 1 else 0) } ?: putNull("is_adult")
                }
            }
            // REPLACE would cascade-delete memberships when renaming a list/group.
            val updated = db.update(entity.collection.table, row, "profile_id=? AND scope=? AND entity_key=?", arrayOf(profile, scopeFor(entity.collection), entity.key))
            if (updated == 0) db.insertOrThrow(entity.collection.table, null, row)
            queue(entity.collection, entity.key, "upsert", entity.portableValueIfEligible(), entity.parentId)
            if (affectsLibraryCounts(entity, previous)) libraryChanged = true
            if (affectsLegacyView(entity) || previous?.let(::affectsLegacyView) == true) legacyChanged = true
            if (affectsTrackerDelivery(entity) || previous?.let(::affectsTrackerDelivery) == true) trackerDeliveryChanged = true
            changed = true
            return true
        }

        fun remove(collection: LocalCollection, key: String): Boolean {
            if (origin == MutationOrigin.REMOTE) require(collection.portable)
            val previous = entity(collection, key) ?: return false
            requireNoRemoteOverwrite(collection, key)
            val child = when (collection) { LocalCollection.LIST -> LocalCollection.LIST_MEMBER; LocalCollection.GROUP -> LocalCollection.GROUP_MEMBER; else -> null }
            if (child != null) {
                val args = arrayOf(profile, scope, child.name, key)
                if (origin == MutationOrigin.REMOTE) check(!db.query("sync_outbox", arrayOf("op_id"), "profile_id=? AND scope=? AND collection=? AND parent_id=?", args, null, null, null, "1").use { it.moveToFirst() }) { "Remote deletion conflicts with local membership intent" }
                db.delete("sync_outbox", "profile_id=? AND scope=? AND collection=? AND parent_id=?", args)
            }
            db.delete(collection.table, "profile_id=? AND scope=? AND entity_key=?", arrayOf(profile, scopeFor(collection), key))
            if (collection == LocalCollection.LIST) db.delete(LocalCollection.LOCAL_SETTING.table,
                "profile_id=? AND scope=? AND entity_key=?", arrayOf(profile, LOCAL_PROFILE, listKindsSettingKey(profile, scope, key)))
            queue(collection, key, "delete", null, previous.parentId)
            if (affectsLibraryCounts(previous, null)) libraryChanged = true
            if (affectsLegacyView(previous)) legacyChanged = true
            if (affectsTrackerDelivery(previous)) trackerDeliveryChanged = true
            changed = true
            return true
        }

        fun activateBinding(next: CloudBinding, replaceExisting: Boolean = false) {
            check(origin == MutationOrigin.LOCAL)
            val previous = db.query("profile_bindings", arrayOf("account_id", "remote_profile_id"), "profile_id=?", arrayOf(profile), null, null, null).use {
                if (it.moveToFirst()) CloudBinding(it.getString(0), it.getString(1)) else null
            }
            require(previous == null || previous == next || replaceExisting) { "Changing a cloud account/profile requires an explicit choice" }
            if (binding == next) return
            db.insertWithOnConflict("profile_bindings", null, ContentValues().apply {
                put("profile_id", profile); put("account_id", next.accountId); put("remote_profile_id", next.remoteProfileId); put("active", 1)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            binding = next
            scope = next.scope
            trackerDeliveryChanged = true
            libraryChanged = true
            legacyChanged = true
            changed = true
        }

        fun signOut(expected: CloudBinding) {
            check(origin == MutationOrigin.LOCAL)
            check(binding == expected)
            db.update("profile_bindings", ContentValues().apply { put("active", 0) }, "profile_id=?", arrayOf(profile))
            binding = null
            scope = GUEST
            trackerDeliveryChanged = true
            libraryChanged = true
            legacyChanged = true
            changed = true
        }

        fun outbox(includeBlocked: Boolean = false): List<OutboxOperation> {
            val activeBinding = binding ?: return emptyList()
            if (scope == GUEST) return emptyList()
            return db.query("sync_outbox", arrayOf("op_id", "collection", "entity_key", "base_revision", "action", "payload", "sent", "blocked"),
                "profile_id=? AND scope=?" + (if (includeBlocked) "" else " AND blocked=0"), arrayOf(profile, scope), null, null, "sequence", "50").use {
                buildList { while (it.moveToNext()) add(OutboxOperation(it.getString(0), activeBinding, LocalCollection.valueOf(it.getString(1)), it.getString(2), it.getLong(3), it.getString(4),
                    if (it.isNull(5)) null else storageJson.parseToJsonElement(it.getString(5)).jsonObject, it.getInt(6) != 0, it.getInt(7) != 0)) }
            }
        }

        /** Mark before returning any bytes to transport: retries can never rewrite an uncertain request. */
        fun claimOutbox(): List<OutboxOperation> {
            check(binding != null && origin != MutationOrigin.MIGRATION)
            var bytes = 0
            val pending = outbox().distinctBy { it.collection to it.entityKey }.takeWhile {
                bytes += (it.value?.toString()?.toByteArray(Charsets.UTF_8)?.size ?: 0) + 1024
                bytes <= 128 * 1024 - 4096
            }
            for (op in pending) db.update("sync_outbox", ContentValues().apply { put("sent", 1) }, "op_id=? AND profile_id=? AND scope=?", arrayOf(op.opId, profile, scope))
            return pending.map { it.copy(sent = true) }
        }

        fun acknowledge(opId: String, revision: Long): Boolean {
            require(revision > 0)
            val operation = db.query("sync_outbox", arrayOf("collection", "entity_key", "sent", "blocked"), "profile_id=? AND scope=? AND op_id=?",
                arrayOf(profile, scope, opId), null, null, null).use {
                if (!it.moveToFirst()) return false
                check(it.getInt(2) != 0 && it.getInt(3) == 0) { "An unsent operation cannot be acknowledged" }
                LocalCollection.valueOf(it.getString(0)) to it.getString(1)
            }
            db.delete("sync_outbox", "profile_id=? AND scope=? AND op_id=?", arrayOf(profile, scope, opId))
            val nextRevision = maxOf(revision, revision(operation.first, operation.second))
            recordRevision(operation.first, operation.second, nextRevision)
            // Supersede a never-sent successor after our receipt; claimed operations remain immutable.
            db.update("sync_outbox", ContentValues().apply {
                put("op_id", UUID.randomUUID().toString()); put("base_revision", nextRevision)
            }, "profile_id=? AND scope=? AND collection=? AND entity_key=? AND sent=0",
                arrayOf(profile, scope, operation.first.name, operation.second))
            changed = true
            return true
        }

        fun recordRevision(collection: LocalCollection, key: String, revision: Long) {
            require(revision >= 0 && scope != GUEST)
            val previous = revision(collection, key)
            require(revision >= previous) { "Server revision cannot move backwards" }
            if (revision == previous) return
            db.insertWithOnConflict("entity_revisions", null, ContentValues().apply {
                put("profile_id", profile); put("scope", scope); put("collection", collection.name); put("entity_key", key); put("revision", revision)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }

        fun cursor(): String? = db.query("sync_cursors", arrayOf("cursor"), "profile_id=? AND scope=?", arrayOf(profile, scope), null, null, null).use { if (it.moveToFirst()) it.getString(0) else null }

        fun setCursor(value: String) {
            require(scope != GUEST && Regex("[A-Za-z0-9_-]{16,512}").matches(value))
            if (cursor() == value) return
            db.insertWithOnConflict("sync_cursors", null, ContentValues().apply { put("profile_id", profile); put("scope", scope); put("cursor", value) }, SQLiteDatabase.CONFLICT_REPLACE)
            changed = true
        }

        fun migrationComplete(name: String): Boolean = migrationSourceSha256(name) != null

        fun migrationSourceSha256(name: String): String? = db.query("migration_state", arrayOf("source_sha256"),
            "profile_id=? AND name=?", arrayOf(profile, name), null, null, null).use { if (it.moveToFirst()) it.getString(0) else null }

        fun legacySection(name: String): String? = db.query("legacy_sections", arrayOf("payload"), "profile_id=? AND scope=? AND section=?", arrayOf(profile, scope, name), null, null, null).use { if (it.moveToFirst()) it.getString(0) else null }

        fun retainLegacySection(name: String, raw: String) {
            check(origin == MutationOrigin.MIGRATION)
            validateLocalId(name)
            require(raw.toByteArray(Charsets.UTF_8).size <= 8 * 1024 * 1024)
            db.insertOrThrow("legacy_sections", null, ContentValues().apply { put("profile_id", profile); put("scope", scope); put("section", name); put("payload", raw) })
            changed = true
        }

        fun collectionCounts(): Map<LocalCollection, Int> = LocalCollection.entries.associateWith { type ->
            db.rawQuery("SELECT COUNT(*) FROM ${type.table} WHERE profile_id=? AND scope=?", arrayOf(profile, scopeFor(type))).use {
                it.moveToFirst()
                it.getLong(0).also { count -> require(count in 0..Int.MAX_VALUE.toLong()) }.toInt()
            }
        }

        fun completeMigration(name: String, sourceSha256: String, expectedCounts: Map<LocalCollection, Int>) {
            check(origin == MutationOrigin.MIGRATION)
            validateLocalId(name)
            require(Regex("[0-9a-f]{64}").matches(sourceSha256))
            val counts = collectionCounts()
            require(LocalCollection.entries.all { type ->
                val expected = expectedCounts.getOrDefault(type, 0)
                expected >= 0 && counts.getValue(type) == expected
            }) { "Migration counts differ" }
            db.insertOrThrow("migration_state", null, ContentValues().apply {
                put("profile_id", profile); put("name", name); put("source_sha256", sourceSha256); put("completed_at", System.currentTimeMillis())
            })
            changed = true
        }

        private fun requireNoRemoteOverwrite(collection: LocalCollection, key: String) {
            if (origin != MutationOrigin.REMOTE) return
            check(!db.query("sync_outbox", arrayOf("op_id"), "profile_id=? AND scope=? AND collection=? AND entity_key=?", arrayOf(profile, scope, collection.name, key), null, null, null, "1").use { it.moveToFirst() }) {
                "Remote changes conflict with pending local intent"
            }
        }

        private fun scopeFor(collection: LocalCollection): String = if (collection == LocalCollection.LOCAL_SETTING) LOCAL_PROFILE else scope

        private fun revision(collection: LocalCollection, key: String): Long = db.query("entity_revisions", arrayOf("revision"),
            "profile_id=? AND scope=? AND collection=? AND entity_key=?", arrayOf(profile, scope, collection.name, key), null, null, null).use { if (it.moveToFirst()) it.getLong(0) else 0L }

        private fun queue(collection: LocalCollection, key: String, action: String, payload: JsonObject?, parentId: String?) {
            val activeBinding = binding ?: return
            if (origin != MutationOrigin.LOCAL || !collection.portable) return
            val raw = payload?.toString()
            val unsent = db.query("sync_outbox", arrayOf("op_id"), "profile_id=? AND scope=? AND collection=? AND entity_key=? AND sent=0", arrayOf(profile, scope, collection.name, key), null, null, "sequence DESC", "1").use { if (it.moveToFirst()) it.getString(0) else null }
            val values = ContentValues().apply {
                put("action", action); put("payload", raw); put("parent_id", parentId)
                put("blocked", if ((raw?.toByteArray(Charsets.UTF_8)?.size ?: 0) + 1024 > MAX_OPERATION_BYTES) 1 else 0)
            }
            if (unsent != null) db.update("sync_outbox", values, "op_id=?", arrayOf(unsent))
            else {
                values.put("profile_id", profile); values.put("scope", scope); values.put("account_id", activeBinding.accountId); values.put("remote_profile_id", activeBinding.remoteProfileId)
                values.put("op_id", UUID.randomUUID().toString()); values.put("collection", collection.name); values.put("entity_key", key); values.put("base_revision", revision(collection, key))
                db.insertOrThrow("sync_outbox", null, values)
            }
        }
    }

    private fun readBinding(db: SQLiteDatabase, profile: String): CloudBinding? = db.query("profile_bindings", arrayOf("account_id", "remote_profile_id"),
        "profile_id=? AND active=1", arrayOf(profile), null, null, null).use { if (it.moveToFirst()) CloudBinding(it.getString(0), it.getString(1)) else null }

    private fun LocalEntity.portableValueIfEligible() = if (collection.portable) portableValue() else null

    private companion object { const val GUEST = "guest"; const val LOCAL_PROFILE = "local-profile" }
}
