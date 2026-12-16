package com.anilili.data.extensions

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.anilili.data.storage.MediaDatabase
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal class NativeParentState(val packageKey: String, val repositoryUrl: String, val nativeId: String,
    val active: Boolean, val lifecycle: Long, val currentCode: NativePackageCode?, val previousSha256: String?) {
    override fun toString() = "NativeParentState"
}
internal class NativeCodeReview internal constructor(internal val nonce: String, val context: NativeSourcePreferences.NativePreferenceContext,
    val stamp: NativePreferenceStamp, val offer: NativeRepositoryOfferState?, val code: NativePackageCode,
    internal val parentLifecycle: Long, internal val bindingRevision: Long, internal val expiresAt: Long) {
    override fun toString() = "NativeCodeReview"
}
internal class NativeCodeConsent internal constructor(internal val review: NativeCodeReview, internal val payloadSha256: String) {
    override fun toString() = "NativeCodeConsent"
}
internal class NativeInstalledPackage(val installation: InstalledExtensionSource, val source: NativeSourceDescription,
    val parent: NativeParentState, val profileId: String, val configurationRevision: Long, val authoritySha256: String) {
    override fun toString() = "NativeInstalledPackage"
}

/** Subordinate registry storage. Metadata review cannot mint execution authority. */
internal class NativePackageStore(private val database: MediaDatabase, private val metadata: NativeRepositoryMetadataStore,
    private val preferences: NativeSourcePreferences, private val clock: () -> Long) {
    private val reviews = ConcurrentHashMap<String, NativeCodeReview>()
    fun discard(review: NativeCodeReview) { reviews.remove(review.nonce, review) }

    /** Keep the registry lock until deletion completes so a concurrent commit cannot lose its bytes. */
    suspend fun collectFiles(files: NativeExtensionFiles, recovery: NativeRuntimeRecovery? = null): Int {
        val operation = currentCoroutineContext()
        return database.registryTransaction {
            val retained = mutableMapOf<String, Long>()
            val retainedCode = mutableMapOf<String, NativePackageCode>()
            fun keepArtifact(artifact: NativeExtensionArtifact) {
                val previous = retained.put(artifact.sha256, artifact.bytes)
                require(previous == null || previous == artifact.bytes) { "Native artifact reference disagrees" }
            }
            fun keep(code: NativePackageCode) {
                retainedCode[code.snapshotSha256] = code
                keepArtifact(code.artifact)
            }
            query("extension_native_code_snapshots", arrayOf("package_key", "code_sha256"), null, null, null, null, null, "513").use {
                require(it.count <= 512)
                while (it.moveToNext()) { operation.ensureActive(); keep(readCode(it.text("package_key"), it.text("code_sha256"))) }
            }
            query("extension_native_packages", arrayOf("package_key"), null, null, null, null, null, "257").use {
                require(it.count <= 256)
                while (it.moveToNext()) {
                    operation.ensureActive(); val key = it.text("package_key"); require(EXTENSION_HASH.matches(key))
                    // Missing or damaged current/rollback snapshots must stop GC, not erase recovery bytes.
                    val parent = requireNotNull(parentRow(key)); parent.currentCode?.let(::keep)
                    parent.previousSha256?.let { sha -> keep(readCode(key, sha)) }
                }
            }
            query("extension_native_pending_approvals", null, "expires_at>?", arrayOf(now().toString()), null, null, null, "33").use {
                require(it.count <= 32)
                while (it.moveToNext()) {
                    operation.ensureActive()
                    val bytes = it.text("payload").toByteArray(Charsets.UTF_8)
                    require(bytes.size <= 65536 && extensionSha256(bytes) == it.text("payload_sha256")) { "Damaged native pending reference preserved" }
                    val code = NativePackageCodec.code(extensionJson(bytes, 65536).getValue("code").extensionObject())
                    require(code.snapshotSha256 == it.text("code_sha256") && code.packageKey == it.text("package_key")
                        && code.artifact.sha256 == it.text("artifact_sha256") && code.artifact.bytes == it.number("artifact_bytes"))
                    keep(code)
                }
            }
            val runtime = nativeRuntimeLeases()
            runtime.forEach { keepArtifact(it.artifact) }
            recovery?.collect(retainedCode.values, operation, runtime)
            files.collectWhileRegistryLocked(retained.keys, operation)
        }
    }

    suspend fun parent(packageKey: String): NativeParentState? {
        require(EXTENSION_HASH.matches(packageKey))
        return database.registryTransaction { parentRow(packageKey) }
    }

    /** Public device code groups, including packages the current profile has not approved. */
    suspend fun packagePage(offset: Int = 0): List<NativeParentState> {
        require(offset in 0..256 && offset % 40 == 0)
        return database.registryTransaction {
            rawQuery("SELECT package_key FROM extension_native_packages WHERE active=1 ORDER BY native_id COLLATE NOCASE,package_key LIMIT 40 OFFSET ?", arrayOf(offset.toString())).use { rows ->
                buildList { while (rows.moveToNext()) add(requireNotNull(parentRow(rows.getString(0)))) }
            }
        }
    }

    /** Only this profile's current exact-code grants. Inventory never loads provider classes. */
    suspend fun installedSources(profile: String): List<NativeInstalledPackage> = database.registryTransaction {
        preferences.requireActiveProfile(profile)
        rawQuery("SELECT c.owner_key $NATIVE_ACTIVE_SOURCE_ROWS WHERE c.profile_id=? ORDER BY c.display_name COLLATE NOCASE,c.owner_key LIMIT 129", arrayOf(profile)).use { rows ->
            require(rows.count <= 128) { "Native source inventory limit" }
            buildList { while (rows.moveToNext()) add(installedRow(profile, rows.getString(0))) }
        }
    }

    /** Capture inactive profile browser owners before the existing profile-removal purge. */
    suspend fun historicalPackages(profile: String): List<String> {
        com.anilili.data.storage.validateLocalId(profile)
        return database.registryTransaction {
            val tables = listOf("extension_native_profile_bindings", "extension_native_children",
                "extension_native_code_grants", "extension_native_pending_approvals")
            val sql = tables.joinToString(" UNION ") { "SELECT package_key FROM $it WHERE profile_id=?" } + " ORDER BY package_key LIMIT 257"
            rawQuery(sql, Array(tables.size) { profile }).use { rows ->
                require(rows.count <= 256) { "Native historical package limit" }
                buildList { while (rows.moveToNext()) add(rows.getString(0).also { require(EXTENSION_HASH.matches(it)) }) }
            }
        }
    }

    suspend fun review(context: NativeSourcePreferences.NativePreferenceContext, offer: NativeRepositoryOfferState,
        code: NativePackageCode): NativeCodeReview {
        require(preferences.owns(context) && context.isStaged()); val stamp = context.stamp()
        require(stamp.packageKey == code.packageKey && code.packageKey == offer.offer.packageKey
            && code.repositoryUrl == offer.offer.repositoryUrl && code.nativeId == offer.offer.internalName
            && code.explicitIdentity == offer.offer.explicitPackageIdentity)
        if (code.nativeVersion != null && code.nativeVersion >= 0 && offer.offer.declaredVersion != null && offer.offer.declaredVersion >= 0)
            require(code.nativeVersion == offer.offer.declaredVersion)
        val review = database.registryTransaction {
            context.requireStamp(stamp); metadata.requireCurrent(this, offer)
            NativeCodeReview(UUID.randomUUID().toString(), context, stamp, offer, code,
                parentRow(code.packageKey)?.lifecycle ?: 0, bindingRevision(stamp.profileId, code.packageKey), nextTime())
        }
        return registerReview(review)
    }

    /** Review retained local code without requiring a repository offer or loading another profile. */
    suspend fun reviewInstalled(context: NativeSourcePreferences.NativePreferenceContext, expected: NativeParentState,
        rollback: Boolean = false): NativeCodeReview {
        require(preferences.owns(context) && context.isStaged()); val stamp = context.stamp()
        require(stamp.packageKey == expected.packageKey)
        val review = database.registryTransaction {
            context.requireStamp(stamp)
            val parent = requireNotNull(parentRow(expected.packageKey))
            check(parent.active && parent.lifecycle == expected.lifecycle) { "Installed native package changed" }
            val code = if (rollback) readCode(parent.packageKey, requireNotNull(parent.previousSha256) { "No retained native rollback" })
                else requireNotNull(parent.currentCode)
            NativeCodeReview(UUID.randomUUID().toString(), context, stamp, null, code, parent.lifecycle,
                bindingRevision(stamp.profileId, code.packageKey), nextTime())
        }
        return registerReview(review)
    }

    suspend fun requireReview(review: NativeCodeReview) = database.registryTransaction { currentReview(review) }

    private fun registerReview(review: NativeCodeReview): NativeCodeReview {
        synchronized(reviews) {
            reviews.entries.filter { it.value.expiresAt <= now() }.forEach { reviews.remove(it.key, it.value) }
            require(reviews.size < 32) { "Native code review limit" }
            reviews[review.nonce] = review
        }
        return review
    }

    /** Called by the explicit native-code approval action, never repository add or restoration. */
    suspend fun approve(review: NativeCodeReview): NativeCodeConsent = approveInternal(review, false)

    /** Reuse only this profile's persisted grant for the exact current installed code. */
    suspend fun approveGranted(review: NativeCodeReview): NativeCodeConsent = approveInternal(review, true)

    private suspend fun approveInternal(review: NativeCodeReview, existingGrant: Boolean): NativeCodeConsent {
        check(reviews.remove(review.nonce, review)) { "Native code review was already consumed" }
        val payload = reviewPayload(review); val bytes = extensionCanonical(payload); require(bytes.size <= 65536)
        val hash = extensionSha256(bytes)
        database.registryTransaction(write = true) {
            currentReview(review)
            if (existingGrant) {
                require(review.offer == null && parentRow(review.code.packageKey)?.currentCode?.snapshotSha256 == review.code.snapshotSha256)
                query("extension_native_code_grants", arrayOf("code_sha256"), "profile_id=? AND package_key=? AND code_sha256=?",
                    arrayOf(review.stamp.profileId, review.code.packageKey, review.code.snapshotSha256), null, null, null).use {
                    require(it.moveToFirst()) { "Native executable code needs approval for this profile" }
                }
            }
            delete("extension_native_pending_approvals", "expires_at<=?", arrayOf(now().toString()))
            rawQuery("SELECT COUNT(*) FROM extension_native_pending_approvals", null).use { it.moveToFirst(); require(it.getInt(0) < 32) }
            insertOrThrow("extension_native_pending_approvals", null, ContentValues().apply {
                put("nonce", review.nonce); put("profile_id", review.stamp.profileId); put("package_key", review.code.packageKey)
                put("code_sha256", review.code.snapshotSha256); put("artifact_sha256", review.code.artifact.sha256); put("artifact_bytes", review.code.artifact.bytes)
                put("expires_at", review.expiresAt); put("payload", bytes.toString(Charsets.UTF_8)); put("payload_sha256", hash)
            })
        }
        return NativeCodeConsent(review, hash)
    }

    suspend fun requireConsent(consent: NativeCodeConsent) = database.registryTransaction { pending(consent) }

    suspend fun cancel(consent: NativeCodeConsent) = database.registryTransaction(write = true) {
        delete("extension_native_pending_approvals", "nonce=? AND payload_sha256=?", arrayOf(consent.review.nonce, consent.payloadSha256))
    }

    suspend fun commit(consent: NativeCodeConsent, discovery: NativeProfileDiscovery): NativeParentState {
        val checked = NativePackageCodec.discovery(extensionJson(extensionCanonical(NativePackageCodec.discovery(discovery)), 256 * 1024))
        val review = consent.review
        require(checked.profileId == review.stamp.profileId && checked.configurationRevision == review.stamp.configurationRevision
            && checked.code.snapshotSha256 == review.code.snapshotSha256)
        val operation = currentCoroutineContext()
        val before = database.registryTransaction { pending(consent); bindingProof(review.stamp.profileId, review.code.packageKey) }
        val journal = preferences.prepareCommit(review.context, before, NativeBindingProof(next(before.revision), review.code.snapshotSha256))
        var failure: Throwable? = null
        var result: NativeParentState? = null
        try { result = database.registryTransaction(write = true) {
            pending(consent); operation.ensureActive()
            val before = parentRow(checked.code.packageKey)
            val changed = before?.active != true || before.currentCode?.snapshotSha256 != checked.code.snapshotSha256
            val lifecycle = if (changed) next(before?.lifecycle ?: 0) else requireNotNull(before).lifecycle
            val previous = if (before?.active == true && before.currentCode?.snapshotSha256 != checked.code.snapshotSha256)
                before.currentCode?.snapshotSha256 else before?.previousSha256
            val state = NativeParentState(checked.code.packageKey, checked.code.repositoryUrl, checked.code.nativeId, true, lifecycle, checked.code, previous)
            if (before == null) rawQuery("SELECT COUNT(*) FROM extension_native_packages", null).use { it.moveToFirst(); require(it.getInt(0) < 256) { "Native package history limit" } }
            saveCode(checked.code); saveParent(state)
            val revision = next(bindingRevision(checked.profileId, checked.code.packageKey))
            val hashes = linkedMapOf<String, JsonElement>()
            checked.sources.forEach { source ->
                operation.ensureActive()
                val bytes = extensionCanonical(NativePackageCodec.source(source)); require(bytes.size <= 8192)
                val hash = extensionSha256(bytes); hashes[source.ownerKey] = JsonPrimitive(hash)
                val row = ContentValues().apply {
                    put("profile_id", checked.profileId); put("owner_key", source.ownerKey); put("package_key", checked.code.packageKey)
                    put("binding_revision", revision); put("identity", source.identity); put("display_name", source.name)
                    put("payload", bytes.toString(Charsets.UTF_8)); put("payload_sha256", hash)
                }
                if (update("extension_native_children", row, "profile_id=? AND owner_key=?", arrayOf(checked.profileId, source.ownerKey)) == 0)
                    insertOrThrow("extension_native_children", null, row)
            }
            val binding = extensionCanonical(JsonObject(hashes)); require(binding.size <= 32768)
            val row = ContentValues().apply {
                put("profile_id", checked.profileId); put("package_key", checked.code.packageKey); put("revision", revision)
                put("code_sha256", checked.code.snapshotSha256); put("configuration_revision", checked.configurationRevision)
                put("source_hashes", binding.toString(Charsets.UTF_8)); put("payload_sha256", extensionSha256(binding))
            }
            if (update("extension_native_profile_bindings", row, "profile_id=? AND package_key=?", arrayOf(checked.profileId, checked.code.packageKey)) == 0)
                insertOrThrow("extension_native_profile_bindings", null, row)
            insertWithOnConflict("extension_native_code_grants", null, ContentValues().apply {
                put("profile_id", checked.profileId); put("package_key", checked.code.packageKey)
                put("code_sha256", checked.code.snapshotSha256); put("approved_at", now())
            }, SQLiteDatabase.CONFLICT_IGNORE)
            requireCapacity()
            pruneCode()
            review.context.requireStamp(review.stamp); journal.apply(); operation.ensureActive()
            delete("extension_native_pending_approvals", "nonce=?", arrayOf(review.nonce))
            state
        } } catch (error: Throwable) { failure = error; throw error }
        finally {
            try { withContext(NonCancellable) {
                val actual = database.registryTransaction { bindingProof(review.stamp.profileId, review.code.packageKey) }
                journal.settle(actual)
            } } catch (recovery: Throwable) {
                if (failure != null) failure.addSuppressed(recovery)
                else throw IllegalStateException("Native package committed; source settings need interrupted-update recovery")
            }
        }
        return requireNotNull(result)
    }

    suspend fun recoverSettings(profile: String, packageKey: String): Boolean {
        preferences.requireActiveProfile(profile)
        val proof = database.registryTransaction { bindingProof(profile, packageKey) }
        return preferences.recover(profile, packageKey, proof)
    }

    suspend fun load(profile: String, ownerKey: String): NativeInstalledPackage {
        preferences.requireActiveProfile(profile); require(EXTENSION_HASH.matches(ownerKey))
        return database.registryTransaction { installedRow(profile, ownerKey) }
    }

    /** Keep exact-code/profile approval stable across a private settings read or atomic edit. */
    suspend fun <T> withSettings(expected: NativeInstalledPackage, action: () -> T): T = database.registryTransaction {
        val actual = installedRow(expected.profileId, expected.installation.ownerKey)
        check(actual.authoritySha256 == expected.authoritySha256) { "Native settings approval changed" }
        val result = action()
        preferences.requireActiveProfile(expected.profileId)
        result
    }

    suspend fun runtimeLeases(): List<NativeRuntimeLease> = database.registryTransaction { nativeRuntimeLeases() }

    /** Broker/death recovery only; caller has proved the old UI process is gone or never launched. */
    suspend fun releaseRuntimeReference(expected: NativeRuntimeLease): Boolean = database.registryTransaction(write = true) {
        releaseNativeRuntimeLease(expected)
    }

    /** Pin before registry publication; repair cannot slip between grant check and lease insertion. */
    suspend fun pinRuntime(expected: NativeInstalledPackage, files: NativeExtensionFiles, host: String, abi: String, instance: String): NativeRuntimeHandle {
        val code = requireNotNull(expected.parent.currentCode)
        val lease = NativeRuntimeLease(UUID.randomUUID().toString(), code.packageKey, code.artifact, host, abi, instance, now())
        val pin = files.pin(code.artifact)
        try {
            database.registryTransaction(write = true) {
                val actual = installedRow(expected.profileId, expected.installation.ownerKey)
                check(actual.authoritySha256 == expected.authoritySha256 && actual.parent.currentCode?.snapshotSha256 == code.snapshotSha256)
                insertNativeRuntimeLease(lease)
            }
            currentCoroutineContext().ensureActive()
            return NativeRuntimeHandle(lease, pin) { releaseRuntimeReference(lease); Unit }
        } catch (failure: Throwable) {
            try { withContext(NonCancellable) { database.registryTransaction(write = true) { releaseNativeRuntimeLease(lease) } } }
            catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            finally { pin.close() }
            throw failure
        }
    }

    suspend fun requireRuntimeIdle(artifact: NativeExtensionArtifact) = database.registryTransaction {
        check(nativeRuntimeLeases().none { it.artifact.sha256 == artifact.sha256 }) { "Close native settings before repairing this code" }
    }

    /** Synchronous cache mutation under the same registry fence as lease creation. */
    suspend fun <T> withIdleRuntime(artifact: NativeExtensionArtifact, action: () -> T): T = database.registryTransaction {
        check(nativeRuntimeLeases().none { it.artifact.sha256 == artifact.sha256 }) { "Close native settings before clearing this cache" }
        action()
    }

    private fun SQLiteDatabase.installedRow(profile: String, ownerKey: String): NativeInstalledPackage {
        preferences.requireActiveProfile(profile); require(EXTENSION_HASH.matches(ownerKey))
        val sourceRow = query("extension_native_children", null, "profile_id=? AND owner_key=?", arrayOf(profile, ownerKey), null, null, null).use {
            require(it.moveToFirst()) { "Native source is not installed for this profile" }
            val bytes = it.text("payload").toByteArray(Charsets.UTF_8)
            require(bytes.size <= 8192 && extensionSha256(bytes) == it.text("payload_sha256")) { "Damaged native source snapshot" }
            val source = NativePackageCodec.source(extensionJson(bytes, 8192))
            require(source.ownerKey == ownerKey && source.packageKey == it.text("package_key") && source.identity == it.text("identity") && source.name == it.text("display_name"))
            Triple(source, it.number("binding_revision"), it.text("payload_sha256"))
        }
        val source = sourceRow.first
        val parent = requireNotNull(parentRow(source.packageKey)?.takeIf { it.active }) { "Native package is unavailable" }
        val code = requireNotNull(parent.currentCode)
        var configuration = 0L
        query("extension_native_profile_bindings", null, "profile_id=? AND package_key=?", arrayOf(profile, source.packageKey), null, null, null).use {
            require(it.moveToFirst() && it.number("revision") == sourceRow.second && it.text("code_sha256") == code.snapshotSha256) { "This profile needs the current native package approval" }
            val bytes = it.text("source_hashes").toByteArray(Charsets.UTF_8)
            require(extensionSha256(bytes) == it.text("payload_sha256")) { "Damaged native binding" }
            val hashes = extensionJson(bytes, 32768)
            require(hashes[ownerKey]?.extensionString(64, EXTENSION_HASH) == sourceRow.third)
            configuration = it.number("configuration_revision", 0)
        }
        require(source.nativeVersion == code.nativeVersion)
        query("extension_native_code_grants", null, "profile_id=? AND package_key=? AND code_sha256=?",
            arrayOf(profile, code.packageKey, code.snapshotSha256), null, null, null).use { require(it.moveToFirst()) { "Native executable code has not been approved for this profile" } }
        val installation = InstalledExtensionSource(ownerKey, code.repositoryUrl, source.identity, source.name, source.version, source.versionCode,
            sourceRow.third, sourceRow.second, true, null)
        val authority = extensionSha256(extensionCanonical(buildJsonObject {
            put("profile", profile); put("package", code.packageKey); put("parentLifecycle", parent.lifecycle)
            put("code", code.snapshotSha256); put("bindingRevision", sourceRow.second); put("source", sourceRow.third); put("configuration", configuration)
        }))
        preferences.requireActiveProfile(profile)
        return NativeInstalledPackage(installation, source, parent, profile, configuration, authority)
    }

    suspend fun containsSource(profile: String, ownerKey: String): Boolean {
        preferences.requireActiveProfile(profile); require(EXTENSION_HASH.matches(ownerKey))
        return database.registryTransaction {
            query("extension_native_children", arrayOf("owner_key"), "profile_id=? AND owner_key=?", arrayOf(profile, ownerKey), null, null, null)
                .use { it.moveToFirst() }
        }
    }

    suspend fun uninstall(expected: NativeParentState) = database.registryTransaction(write = true) {
        val current = requireNotNull(parentRow(expected.packageKey))
        check(current.lifecycle == expected.lifecycle)
        saveParent(NativeParentState(current.packageKey, current.repositoryUrl, current.nativeId, false, next(current.lifecycle), null, null))
        delete("extension_native_code_grants", "package_key=?", arrayOf(current.packageKey))
        delete("extension_native_pending_approvals", "package_key=?", arrayOf(current.packageKey))
        pruneCode()
    }

    private fun SQLiteDatabase.pending(consent: NativeCodeConsent) {
        val review = consent.review; currentReview(review)
        query("extension_native_pending_approvals", null, "nonce=?", arrayOf(review.nonce), null, null, null).use {
            require(it.moveToFirst()) { "Explicit native code approval is missing or expired" }
            val bytes = it.text("payload").toByteArray(Charsets.UTF_8)
            require(bytes.size <= 65536 && extensionSha256(bytes) == consent.payloadSha256 && it.text("payload_sha256") == consent.payloadSha256
                && bytes.contentEquals(extensionCanonical(reviewPayload(review))) && it.text("profile_id") == review.stamp.profileId
                && it.text("package_key") == review.code.packageKey && it.text("code_sha256") == review.code.snapshotSha256
                && it.text("artifact_sha256") == review.code.artifact.sha256 && it.number("artifact_bytes") == review.code.artifact.bytes
                && it.number("expires_at") == review.expiresAt) { "Native code approval changed" }
        }
    }
    private fun SQLiteDatabase.currentReview(review: NativeCodeReview) {
        require(preferences.owns(review.context)); review.context.requireStamp(review.stamp)
        check(now() < review.expiresAt && (parentRow(review.code.packageKey)?.lifecycle ?: 0) == review.parentLifecycle
            && bindingRevision(review.stamp.profileId, review.code.packageKey) == review.bindingRevision) { "Native package review changed or expired" }
        if (review.offer != null) metadata.requireCurrent(this, review.offer)
        else {
            val parent = requireNotNull(parentRow(review.code.packageKey))
            require(parent.active && (parent.currentCode?.snapshotSha256 == review.code.snapshotSha256 || parent.previousSha256 == review.code.snapshotSha256)) {
                "Reviewed native code is no longer retained"
            }
            require(readCode(parent.packageKey, review.code.snapshotSha256).snapshotSha256 == review.code.snapshotSha256)
        }
    }

    private fun SQLiteDatabase.parentRow(key: String): NativeParentState? =
        query("extension_native_packages", null, "package_key=?", arrayOf(key), null, null, null).use {
            if (!it.moveToFirst()) null else {
                val active = it.number("active", 0, 1) == 1L; val current = it.optional("current_sha256")?.let { sha -> readCode(key, sha) }
                val row = NativeParentState(key, it.text("base_url"), it.text("native_id"), active, it.number("lifecycle"), current, it.optional("previous_sha256"))
                require(if (active) current != null && current.packageKey == key && current.repositoryUrl == row.repositoryUrl && current.nativeId == row.nativeId
                    else current == null && row.previousSha256 == null)
                row.previousSha256?.let { sha -> require(sha != current?.snapshotSha256); readCode(key, sha) }
                row
            }
        }
    private fun SQLiteDatabase.readCode(key: String, sha: String): NativePackageCode {
        require(EXTENSION_HASH.matches(key) && EXTENSION_HASH.matches(sha))
        return query("extension_native_code_snapshots", null, "package_key=? AND code_sha256=?", arrayOf(key, sha), null, null, null).use {
            require(it.moveToFirst()) { "Native code snapshot is missing" }
            val bytes = it.text("payload").toByteArray(Charsets.UTF_8)
            require(extensionSha256(bytes) == sha)
            NativePackageCodec.code(extensionJson(bytes, 65536)).also { code -> require(code.packageKey == key && code.snapshotSha256 == sha
                && code.artifact.sha256 == it.text("artifact_sha256") && code.artifact.bytes == it.number("artifact_bytes")) }
        }
    }
    private fun SQLiteDatabase.bindingRevision(profile: String, key: String): Long = query("extension_native_profile_bindings", arrayOf("revision"),
        "profile_id=? AND package_key=?", arrayOf(profile, key), null, null, null).use { if (it.moveToFirst()) it.number("revision") else 0 }
    private fun SQLiteDatabase.bindingProof(profile: String, key: String): NativeBindingProof = query("extension_native_profile_bindings", arrayOf("revision", "code_sha256"),
        "profile_id=? AND package_key=?", arrayOf(profile, key), null, null, null).use {
        if (it.moveToFirst()) NativeBindingProof(it.number("revision"), it.text("code_sha256")) else NativeBindingProof(0, null)
    }
    private fun SQLiteDatabase.saveCode(code: NativePackageCode) {
        val bytes = extensionCanonical(NativePackageCodec.code(code)); require(bytes.size <= 65536)
        insertWithOnConflict("extension_native_code_snapshots", null, ContentValues().apply {
            put("package_key", code.packageKey); put("code_sha256", code.snapshotSha256); put("artifact_sha256", code.artifact.sha256)
            put("artifact_bytes", code.artifact.bytes); put("payload", bytes.toString(Charsets.UTF_8))
        }, SQLiteDatabase.CONFLICT_IGNORE)
        require(readCode(code.packageKey, code.snapshotSha256).snapshotSha256 == code.snapshotSha256)
    }
    private fun SQLiteDatabase.saveParent(state: NativeParentState) {
        val row = ContentValues().apply {
            put("package_key", state.packageKey); put("base_url", state.repositoryUrl); put("native_id", state.nativeId)
            put("active", if (state.active) 1 else 0); put("lifecycle", state.lifecycle)
            put("current_sha256", state.currentCode?.snapshotSha256); put("previous_sha256", state.previousSha256)
        }
        if (update("extension_native_packages", row, "package_key=?", arrayOf(state.packageKey)) == 0) insertOrThrow("extension_native_packages", null, row)
    }
    private fun SQLiteDatabase.requireCapacity() {
        rawQuery("SELECT (SELECT COUNT(*) FROM extension_installations WHERE active=1)+($NATIVE_ACTIVE_SOURCE_COUNT)", null).use {
            it.moveToFirst(); require(it.getInt(0) <= 128) { "Installed source limit reached" }
        }
        rawQuery("SELECT COUNT(*),COALESCE(SUM(length(CAST(payload AS BLOB))),0) FROM extension_native_children", null).use {
            it.moveToFirst(); require(it.getLong(0) <= 16384 && it.getLong(1) <= 32L * 1024 * 1024) { "Native binding history limit" }
        }
        rawQuery("SELECT (SELECT COALESCE(SUM(byte_count),0) FROM extension_artifacts)+($NATIVE_INSTALLED_BYTES)", null).use {
            it.moveToFirst(); require(it.getLong(0) <= 128L * 1024 * 1024) { "Installed source storage limit reached" }
        }
    }
    private fun SQLiteDatabase.pruneCode() {
        execSQL("DELETE FROM extension_native_code_snapshots WHERE NOT EXISTS (SELECT 1 FROM extension_native_packages p WHERE p.package_key=extension_native_code_snapshots.package_key AND p.active=1 AND (p.current_sha256=extension_native_code_snapshots.code_sha256 OR p.previous_sha256=extension_native_code_snapshots.code_sha256))")
        execSQL("DELETE FROM extension_native_code_grants WHERE NOT EXISTS (SELECT 1 FROM extension_native_code_snapshots s WHERE s.package_key=extension_native_code_grants.package_key AND s.code_sha256=extension_native_code_grants.code_sha256)")
    }
    private fun reviewPayload(review: NativeCodeReview) = buildJsonObject {
        put("nonce", review.nonce); put("profile", review.stamp.profileId); put("configuration", review.stamp.configurationRevision)
        put("code", NativePackageCodec.code(review.code)); put("parentLifecycle", review.parentLifecycle); put("bindingRevision", review.bindingRevision); put("expiresAt", review.expiresAt)
        val offer = review.offer
        if (offer == null) put("origin", "installed") else {
            put("origin", "repository")
            put("repositoryLifecycle", offer.list.repository.lifecycle); put("catalogRevision", offer.list.repository.catalogRevision)
            put("list", offer.list.url); put("listRevision", offer.list.revision); put("offer", offer.offer.offerKey); put("offerMetadata", offer.offer.metadataSha256)
        }
    }
    private fun Cursor.text(key: String): String = getString(getColumnIndexOrThrow(key))
    private fun Cursor.optional(key: String): String? = getColumnIndexOrThrow(key).let { if (isNull(it)) null else getString(it).also { value -> require(EXTENSION_HASH.matches(value)) } }
    private fun Cursor.number(key: String, min: Long = 1, max: Long = MAX_EXTENSION_INTEGER) = getLong(getColumnIndexOrThrow(key)).also { require(it in min..max) }
    private fun now() = clock().also { require(it in 1..MAX_EXTENSION_INTEGER) }
    private fun nextTime() = (now() + 600).also { require(it <= MAX_EXTENSION_INTEGER) }
    private fun next(value: Long) = (value + 1).also { require(value in 0 until MAX_EXTENSION_INTEGER) }
}

private const val NATIVE_ACTIVE_SOURCE_ROWS = "FROM extension_native_children c JOIN extension_native_packages p ON p.package_key=c.package_key AND p.active=1 JOIN extension_native_profile_bindings b ON b.profile_id=c.profile_id AND b.package_key=c.package_key AND b.revision=c.binding_revision AND b.code_sha256=p.current_sha256 JOIN extension_native_code_grants g ON g.profile_id=c.profile_id AND g.package_key=c.package_key AND g.code_sha256=p.current_sha256"
internal const val NATIVE_ACTIVE_SOURCE_COUNT = "SELECT COUNT(DISTINCT c.owner_key) $NATIVE_ACTIVE_SOURCE_ROWS"
internal const val NATIVE_INSTALLED_BYTES = "SELECT COALESCE(SUM(artifact_bytes),0) FROM (SELECT MAX(s.artifact_bytes) AS artifact_bytes FROM extension_native_code_snapshots s JOIN extension_native_packages p ON p.package_key=s.package_key AND p.active=1 AND (s.code_sha256=p.current_sha256 OR s.code_sha256=p.previous_sha256) GROUP BY s.artifact_sha256)"
