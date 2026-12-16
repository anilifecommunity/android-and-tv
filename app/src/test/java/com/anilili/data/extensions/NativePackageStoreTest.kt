package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteException
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.model.MediaKind
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Registry/consent transactions only. These fixtures do not load code or prove Android DEX. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativePackageStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var metadata: NativeRepositoryMetadataStore
    private lateinit var store: NativePackageStore
    private lateinit var preferences: NativeSourcePreferences
    private lateinit var repository: NativeRepositoryState
    private var profile = "viewer"
    private var clock = 1_800_000_000L
    private val repo = "https://repository.example/repo.json"
    private val list = "https://repository.example/plugins.json"
    @Before fun open() = runBlocking<Unit> {
        context.deleteDatabase("native-packages.db")
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        preferences = NativeSourcePreferences(context) { profile }
        reconnect()
        repository = metadata.add(CloudStreamRepositoryFormat.manifest(repo, """{"name":"Fixture","pluginLists":["$list"]}""".toByteArray()), 0)
    }
    private fun reconnect() {
        database = MediaDatabase(context, "native-packages.db"); metadata = NativeRepositoryMetadataStore(database) { clock }
        store = NativePackageStore(database, metadata, preferences) { clock }
    }
    @After fun close() {
        preferences.pause(); database.close(); context.deleteDatabase("native-packages.db")
        val root = java.io.File(context.noBackupFilesDir, "native-extensions")
        root.listFiles()?.forEach { check(it.delete()) }; if (root.exists()) check(root.delete())
    }
    private fun code(version: Int = 7, id: String = "Fixture", bytes: Long = 100) = NativePackageCode(repo, id, true,
        NativeExtensionArtifact(bytes, extensionSha256("$id:$version".toByteArray())), "fixture.Plugin", version, false)
    private suspend fun offer(code: NativePackageCode): NativeRepositoryOfferState {
        val entries = CloudStreamRepositoryFormat.plugins(repository.manifest, list,
            """[{"internalName":"${code.nativeId}","name":"Fixture","url":"https://download.example/fixture.cs3","version":${code.nativeVersion}}]""".toByteArray())
        metadata.replace(metadata.listState(repository, list), entries)
        return metadata.offer(repository, entries.single().offerKey)
    }
    private fun sources(code: NativePackageCode, count: Int = 2, title: String = "Source") = (1..count).map { number ->
        NativeSourceDescription(code.packageKey, null, NativeCloudStreamSelector("fixture.Provider$number", "$title$number", "b".repeat(64)),
            code.nativeVersion, setOf(MediaKind.ANIME), listOf("en"), setOf("search", "detail", "episodes", "streams"), "general")
    }
    private suspend fun install(code: NativePackageCode = code(), count: Int = 2, title: String = "Source"): NativeParentState {
        val offer = offer(code)
        return preferences.openStaged(profile, code.packageKey).use { context ->
            val review = store.review(context, offer, code); val consent = store.approve(review)
            store.requireConsent(consent)
            store.commit(consent, NativeProfileDiscovery(profile, code, review.stamp.configurationRevision, sources(code, count, title)))
        }
    }

    /** Metadata retention fixture only, deliberately not executable or hash-verified source bytes. */
    private fun retainedFile(code: NativePackageCode): java.io.File {
        val root = java.io.File(context.noBackupFilesDir, "native-extensions").apply { mkdirs() }
        return java.io.File(root, "${code.artifact.sha256}.native").apply { writeText("metadata-only-retention-fixture"); setReadOnly() }
    }

    @Test fun registryGcRetainsCurrentRollbackAndPendingButRemovesUnreferencedBytes() = runBlocking<Unit> {
        val files = NativeExtensionFiles(context)
        val first = code(7); install(first); val prior = retainedFile(first)
        val second = code(8); install(second); val current = retainedFile(second)
        val proposed = code(9); val offer = offer(proposed)
        preferences.openStaged(profile, proposed.packageKey).use { privateContext ->
            val approval = store.approve(store.review(privateContext, offer, proposed))
            val pending = retainedFile(proposed)
            val orphan = java.io.File(current.parentFile, "e".repeat(64) + ".native").apply { writeText("orphan") }
            assertEquals(1, store.collectFiles(files)); assertFalse(orphan.exists())
            assertTrue(prior.exists()); assertTrue(current.exists()); assertTrue(pending.exists())
            store.cancel(approval)
            assertEquals(1, store.collectFiles(files)); assertFalse(pending.exists())
            assertTrue(prior.exists()); assertTrue(current.exists())
        }
    }

    @Test fun damagedRegistryReceiptStopsGcBeforeDeletingRecoveryBytes() = runBlocking<Unit> {
        val code = code(); install(code); val current = retainedFile(code)
        val orphan = java.io.File(current.parentFile, "e".repeat(64) + ".native").apply { writeText("orphan") }
        database.registryTransaction(write = true) { execSQL("UPDATE extension_native_code_snapshots SET payload='{}'") }
        assertTrue(runCatching { store.collectFiles(NativeExtensionFiles(context)) }.isFailure)
        assertTrue(current.exists()); assertTrue(orphan.exists())
    }

    @Test fun registryOwnedCollectionKeepsCurrentRollbackAndPendingRuntimeCaches() = runBlocking<Unit> {
        val files = NativeExtensionFiles(context)
        val recovery = NativeRuntimeRecovery(context, "registry-fixture-host", "armeabi-v7a")
        val first = code(7); install(first)
        val second = code(8); install(second)
        val proposed = code(9); val offer = offer(proposed)
        val runtimeDirectories = listOf(java.io.File(context.noBackupFilesDir, "native-runtime"), java.io.File(context.codeCacheDir, "native-runtime"))
        try {
            val prior = recovery.begin(first.packageKey, first.artifact).use { it.optimizedDirectory }
            val current = recovery.begin(second.packageKey, second.artifact).use { it.optimizedDirectory }
            preferences.openStaged(profile, proposed.packageKey).use { context ->
                val approval = store.approve(store.review(context, offer, proposed))
                val pending = recovery.begin(proposed.packageKey, proposed.artifact).use { it.optimizedDirectory }
                val orphanCode = code(1, "Orphan")
                val orphan = recovery.begin(orphanCode.packageKey, orphanCode.artifact).use { it.optimizedDirectory }
                store.collectFiles(files, recovery)
                assertTrue(prior.exists()); assertTrue(current.exists()); assertTrue(pending.exists()); assertFalse(orphan.exists())
                store.cancel(approval)
                store.collectFiles(files, recovery)
                assertTrue(prior.exists()); assertTrue(current.exists()); assertFalse(pending.exists())
            }
        } finally { runtimeDirectories.forEach { directory -> if (directory.exists()) directory.walkBottomUp().forEach { check(it.delete()) } } }
    }

    @Test fun settingsRpcKeepsExactCodeGrantAcrossUserEditsAndRefusesUpdatedOrDifferentOwner() = runBlocking<Unit> {
        val first = code(7); install(first)
        val installed = store.load(profile, sources(first).first().ownerKey)
        val privateContext = preferences.open(profile, first.packageKey, NativePreferencePurpose.USER_SETTINGS)
        val endpoint = NativeSettingsPreferencesEndpoint(privateContext) {}
        val remote = NativeSettingsPrivateContext(context, NativeSettingsCheckedRpc(store, installed, endpoint))
        try {
            val settings = remote.getSharedPreferences("settings", 0)
            assertTrue(settings.edit().putString("quality", "1080p").commit())
            assertEquals(1L, preferences.configuration(profile, first.packageKey))
            // The editor owns this settings revision until same-code rediscovery refreshes binding.
            assertEquals("1080p", settings.getString("quality", null))
            install(code(8))
            assertTrue(runCatching { settings.edit().putString("quality", "480p").commit() }.exceptionOrNull() is NativeSettingsUnavailable)
            preferences.open(profile, first.packageKey).use { assertEquals("1080p", it.getSharedPreferences("settings", 0).getString("quality", null)) }
            preferences.open(profile, "e".repeat(64), NativePreferencePurpose.USER_SETTINGS).use { other ->
                val foreign = NativeSettingsPreferencesEndpoint(other) {}
                assertTrue(runCatching { NativeSettingsCheckedRpc(store, installed, foreign) }.isFailure)
            }
            preferences.open(profile, first.packageKey).use { runtime ->
                assertTrue(runCatching { NativeSettingsPreferencesEndpoint(runtime) {} }.isFailure)
            }
        } finally { remote.close() }
    }

    @Test fun metadataReviewAndForgedConsentNeverCreateInstalledCodeAuthority() = runBlocking<Unit> {
        val code = code(); val offer = offer(code)
        preferences.openStaged(profile, code.packageKey).use { context ->
            val before = database.registryChanges.value; val review = store.review(context, offer, code)
            assertEquals(before, database.registryChanges.value); assertNull(store.parent(code.packageKey))
            assertTrue(runCatching { store.requireConsent(NativeCodeConsent(review, "0".repeat(64))) }.isFailure)
            assertTrue(runCatching { store.commit(NativeCodeConsent(review, "0".repeat(64)), NativeProfileDiscovery(profile, code, 0, sources(code))) }.isFailure)
            assertTrue(runCatching { store.load(profile, sources(code).first().ownerKey) }.isFailure)
        }
        assertNull(store.parent(code.packageKey))
    }

    @Test fun installedRediscoveryReusesOnlyItsExactProfileGrantWithoutRepositoryAvailability() = runBlocking<Unit> {
        val code = code(); val parent = install(code)
        metadata.remove(repository)
        preferences.openStaged(profile, code.packageKey).use { context ->
            val review = store.reviewInstalled(context, parent)
            assertNull(review.offer); assertEquals(code.snapshotSha256, review.code.snapshotSha256)
            val consent = store.approveGranted(review)
            store.commit(consent, NativeProfileDiscovery(profile, code, review.stamp.configurationRevision, sources(code, 2, "Configured")))
        }
        assertEquals(parent.lifecycle, store.parent(code.packageKey)!!.lifecycle)
        assertEquals("Configured1", store.load(profile, sources(code).first().ownerKey).source.name)
        profile = "other"
        preferences.openStaged(profile, code.packageKey).use { context ->
            assertTrue(runCatching { store.approveGranted(store.reviewInstalled(context, parent)) }.isFailure)
            val reviewed = store.reviewInstalled(context, parent); val consent = store.approve(reviewed)
            store.commit(consent, NativeProfileDiscovery(profile, code, reviewed.stamp.configurationRevision, sources(code, 2, "Other")))
        }
        assertEquals("Other1", store.load(profile, sources(code).first().ownerKey).source.name)
        profile = "viewer"
        assertEquals("Configured1", store.load(profile, sources(code).first().ownerKey).source.name)
    }

    @Test fun rollbackReviewsOnlyRetainedCodeAndInvalidatesOtherPendingParentReviews() = runBlocking<Unit> {
        val old = code(7); install(old)
        val newer = code(8); val parent = install(newer)
        preferences.openStaged(profile, newer.packageKey).use { stagedCurrent ->
            val stale = store.reviewInstalled(stagedCurrent, parent)
            preferences.openStaged(profile, old.packageKey).use { stagedRollback ->
                val reviewed = store.reviewInstalled(stagedRollback, parent, rollback = true)
                assertEquals(old.snapshotSha256, reviewed.code.snapshotSha256)
                val consent = store.approve(reviewed)
                val restored = store.commit(consent, NativeProfileDiscovery(profile, old, reviewed.stamp.configurationRevision, sources(old)))
                assertTrue(restored.lifecycle > parent.lifecycle); assertEquals(newer.snapshotSha256, restored.previousSha256)
                assertEquals(7L, store.load(profile, sources(old).first().ownerKey).installation.versionCode)
            }
            assertTrue(runCatching { store.approve(stale) }.isFailure)
        }
    }

    @Test fun existingGrantDoesNotAuthorizeRollbackNewCodeOrUninstalledReview() = runBlocking<Unit> {
        val old = code(7); install(old)
        val newer = code(8); val parent = install(newer)
        preferences.openStaged(profile, old.packageKey).use { context ->
            assertTrue(runCatching { store.approveGranted(store.reviewInstalled(context, parent, rollback = true)) }.isFailure)
        }
        profile = "other"
        preferences.openStaged(profile, newer.packageKey).use { context ->
            assertTrue(runCatching { store.approveGranted(store.reviewInstalled(context, parent)) }.isFailure)
            val stale = store.reviewInstalled(context, parent)
            store.uninstall(parent)
            assertTrue(runCatching { store.approve(stale) }.isFailure)
            assertTrue(runCatching { store.reviewInstalled(context, parent) }.isFailure)
        }
        assertFalse(store.parent(newer.packageKey)!!.active)
    }

    @Test fun missingRollbackAndExpiredLocalReviewCannotGrantAuthority() = runBlocking<Unit> {
        val code = code(); val parent = install(code)
        preferences.openStaged(profile, code.packageKey).use { context ->
            assertTrue(runCatching { store.reviewInstalled(context, parent, rollback = true) }.isFailure)
            val review = store.reviewInstalled(context, parent)
            clock += 601
            assertTrue(runCatching { store.approveGranted(review) }.isFailure)
        }
        assertEquals(parent.lifecycle, store.parent(code.packageKey)!!.lifecycle)
    }

    @Test fun explicitApprovalAndCompleteCommitPersistOneParentAndAllProfileOwnedSources() = runBlocking<Unit> {
        val code = code(); val children = sources(code)
        val parent = install(code)
        val loaded = children.map { store.load(profile, it.ownerKey) }
        assertTrue(loaded.all { it.parent.lifecycle == parent.lifecycle && it.source.packageKey == code.packageKey })
        assertEquals(children.map { it.identity }, loaded.map { it.installation.identity })
        assertEquals(1L, loaded.first().installation.lifecycle)
        database.registryTransaction { rawQuery("SELECT COUNT(*) FROM sync_outbox", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) } }
        database.close(); reconnect()
        assertEquals(parent.lifecycle, store.parent(code.packageKey)!!.lifecycle)
        assertEquals(loaded.first().authoritySha256, store.load(profile, children.first().ownerKey).authoritySha256)
    }

    @Test fun approvalIsOneUseExpiresAndRejectsChangedOffersOrClosedConfiguration() = runBlocking<Unit> {
        val code = code(); val offer = offer(code)
        preferences.openStaged(profile, code.packageKey).use { context ->
            val review = store.review(context, offer, code); val consent = store.approve(review)
            assertTrue(runCatching { store.approve(review) }.isFailure)
            clock += 601
            assertTrue(runCatching { store.requireConsent(consent) }.isFailure)
            store.cancel(consent)
        }
        val current = metadata.offer(repository, offer.offer.offerKey)
        val context = preferences.openStaged(profile, code.packageKey)
        val review = store.review(context, current, code); context.close()
        assertTrue(runCatching { store.approve(review) }.isFailure)
        preferences.openStaged(profile, code.packageKey).use { private ->
            val pending = store.approve(store.review(private, current, code))
            metadata.replace(metadata.listState(repository, list), listOf(current.offer))
            assertTrue(runCatching { store.requireConsent(pending) }.isFailure)
            store.cancel(pending)
        }
        assertNull(store.parent(code.packageKey))
    }

    @Test fun parentUpdateChangesAllCurrentChildrenAndKeepsRemovedChildrenUnavailableWithoutAliasing() = runBlocking<Unit> {
        val old = code(); val first = install(old, 2)
        val before = store.load(profile, sources(old).first().ownerKey)
        val updated = code(8); val second = install(updated, 1, "Renamed")
        assertTrue(second.lifecycle > first.lifecycle); assertEquals(old.snapshotSha256, second.previousSha256)
        val after = store.load(profile, sources(updated, 1, "Renamed").single().ownerKey)
        assertEquals(before.installation.ownerKey, after.installation.ownerKey)
        assertNotEquals(before.authoritySha256, after.authoritySha256); assertEquals(8L, after.installation.versionCode)
        assertTrue(runCatching { store.load(profile, sources(old).last().ownerKey) }.isFailure)
        database.registryTransaction { rawQuery("SELECT COUNT(*) FROM extension_native_children WHERE profile_id='viewer'", null).use { it.moveToFirst(); assertEquals(2, it.getInt(0)) } }
        assertTrue(runCatching { store.uninstall(first) }.isFailure)
        store.uninstall(second)
        assertFalse(store.parent(updated.packageKey)!!.active)
        assertTrue(runCatching { store.load(profile, after.installation.ownerKey) }.isFailure)
    }

    @Test fun failedGroupCommitRollsBackParentChildrenGrantAndPendingApprovalRemainsRetryable() = runBlocking<Unit> {
        val key = code().packageKey
        preferences.open(profile, key).use { it.getSharedPreferences("sdk", 0).edit().putString("token", "working-private-fixture").apply() }
        val old = code(); val first = install(old)
        val source = store.load(profile, sources(old).first().ownerKey)
        val updated = code(8); val offer = offer(updated)
        preferences.openStaged(profile, updated.packageKey).use { context ->
            val consent = store.approve(store.review(context, offer, updated))
            context.getSharedPreferences("sdk", 0).edit().putString("token", "staged-private-fixture").apply()
            database.registryTransaction { execSQL("CREATE TRIGGER reject_native_group BEFORE UPDATE ON extension_native_children BEGIN SELECT RAISE(ABORT,'fixture'); END") }
            try {
                try { store.commit(consent, NativeProfileDiscovery(profile, updated, 0, sources(updated))); fail("Partial native group committed") }
                catch (_: SQLiteException) { }
            } finally { database.registryTransaction { execSQL("DROP TRIGGER reject_native_group") } }
            assertEquals(first.lifecycle, store.parent(old.packageKey)!!.lifecycle)
            assertEquals(source.authoritySha256, store.load(profile, source.installation.ownerKey).authoritySha256)
            preferences.open(profile, key).use { assertEquals("working-private-fixture", it.getSharedPreferences("sdk", 0).getString("token", null)) }
            store.requireConsent(consent)
            store.commit(consent, NativeProfileDiscovery(profile, updated, 0, sources(updated)))
            preferences.open(profile, key).use { assertEquals("staged-private-fixture", it.getSharedPreferences("sdk", 0).getString("token", null)) }
            assertTrue(runCatching { store.requireConsent(consent) }.isFailure)
        }
    }

    @Test fun profileApprovalAndProviderBindingsCannotTransferAndOtherProfilesNeedNewCodeApproval() = runBlocking<Unit> {
        val code = code(); val first = install(code, title = "PrivateOne")
        val owner = sources(code).first().ownerKey
        val one = store.load(profile, owner)
        profile = "second"
        assertTrue(runCatching { store.load(profile, owner) }.isFailure)
        val second = install(code, title = "PrivateTwo")
        assertEquals(first.lifecycle, second.lifecycle)
        val two = store.load(profile, owner)
        assertNotEquals(one.source.name, two.source.name); assertNotEquals(one.authoritySha256, two.authoritySha256)
        install(code(8))
        profile = "viewer"
        assertTrue(runCatching { store.load(profile, owner) }.isFailure)
    }

    @Test fun combinedInstalledBudgetsRejectAnExtraParentWithoutChangingWorkingState() = runBlocking<Unit> {
        val firstCode = code(bytes = MAX_NATIVE_EXTENSION_BYTES); val first = install(firstCode)
        val secondCode = code(id = "Other", bytes = MAX_NATIVE_EXTENSION_BYTES); install(secondCode)
        val thirdCode = code(id = "Overflow", bytes = 1); val offer = offer(thirdCode)
        preferences.openStaged(profile, thirdCode.packageKey).use { context ->
            val consent = store.approve(store.review(context, offer, thirdCode))
            assertTrue(runCatching { store.commit(consent, NativeProfileDiscovery(profile, thirdCode, 0, sources(thirdCode))) }.isFailure)
            assertNull(store.parent(thirdCode.packageKey)); store.cancel(consent)
        }
        assertEquals(first.lifecycle, store.parent(firstCode.packageKey)!!.lifecycle)
        assertEquals(2, database.registryTransaction { rawQuery("SELECT COUNT(*) FROM extension_native_packages WHERE active=1", null).use { it.moveToFirst(); it.getInt(0) } })
    }

    @Test fun profileRemovalPurgesOnlyItsPrivateBindingsAndApprovalsThroughSharedDatabaseOwner() = runBlocking<Unit> {
        val code = code(); install(code)
        val owner = sources(code).first().ownerKey
        profile = "second"; install(code)
        val before = store.load(profile, owner); val changes = database.registryChanges.value
        database.purgeInactiveProfile("viewer", setOf("guest", "local-profile")) { profile }
        assertTrue(database.registryChanges.value > changes)
        assertEquals(before.authoritySha256, store.load(profile, owner).authoritySha256)
        database.registryTransaction {
            for (table in listOf("extension_native_children", "extension_native_profile_bindings", "extension_native_code_grants", "extension_native_pending_approvals"))
                rawQuery("SELECT COUNT(*) FROM $table WHERE profile_id='viewer'", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        }
        assertTrue(store.parent(code.packageKey)!!.active)
    }

    @Test fun schemaThirteenUpgradeKeepsNativeInventoryAndAddsNoRestoredNativeCodeGrant() = runBlocking<Unit> {
        val code = code(); val offer = offer(code)
        val signed = ExtensionRepositoryRegistry(database).add(ExtensionRepositoryTrust.Official)
        database.writableDatabase.apply {
            for (table in listOf("extension_native_children", "extension_native_profile_bindings", "extension_native_code_grants",
                "extension_native_pending_approvals", "extension_native_code_snapshots", "extension_native_packages")) execSQL("DROP TABLE $table")
            version = 13
        }
        database.close(); reconnect()
        assertEquals(MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        assertEquals(offer.offer.offerKey, metadata.page(repo).single().offerKey)
        assertEquals(signed, ExtensionRepositoryRegistry(database).repositories().single())
        assertNull(store.parent(code.packageKey))
        assertTrue(runCatching { store.load(profile, sources(code).first().ownerKey) }.isFailure)
    }

    @Test fun schemaFourteenUpgradeKeepsExistingApprovalBindingsAndStartsWithNoRuntimeLeases() = runBlocking<Unit> {
        val code = code(); install(code)
        val installed = store.load(profile, sources(code).first().ownerKey)
        database.writableDatabase.apply { execSQL("DROP TABLE extension_native_runtime_leases"); version = 14 }
        database.close(); reconnect()
        assertEquals(MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        assertEquals(installed.authoritySha256, store.load(profile, installed.installation.ownerKey).authoritySha256)
        assertTrue(store.runtimeLeases().isEmpty())
    }

    @Test fun nativeInventorySeparatesPublicCodeGroupsFromTheOriginalProfilesApprovedSources() = runBlocking<Unit> {
        val code = code(); val first = install(code, 2, "First profile")
        val originalOwners = store.installedSources(profile).map { it.source.ownerKey }.toSet()
        assertEquals(2, originalOwners.size)
        assertEquals(first.lifecycle, store.packagePage().single().lifecycle)
        assertTrue(store.packagePage(40).isEmpty())
        assertTrue(runCatching { store.packagePage(-1) }.isFailure)
        assertTrue(runCatching { store.packagePage(1) }.isFailure)
        profile = "other"
        assertEquals(code.snapshotSha256, store.packagePage().single().currentCode!!.snapshotSha256)
        assertTrue(store.installedSources(profile).isEmpty())
        assertTrue(runCatching { store.installedSources("viewer") }.isFailure)
        install(code, 1, "Second profile")
        assertEquals("Second profile1", store.installedSources(profile).single().source.name)
        val update = code(8)
        val updated = install(update, 1, "Updated")
        assertEquals(update.snapshotSha256, store.installedSources(profile).single().parent.currentCode!!.snapshotSha256)
        profile = "viewer"
        assertTrue(store.installedSources(profile).isEmpty()) // Existing old grants cannot approve new code.
        assertEquals(updated.lifecycle, store.packagePage().single().lifecycle)
        profile = "other"; store.uninstall(updated)
        assertTrue(store.packagePage().isEmpty()); assertTrue(store.installedSources(profile).isEmpty())
    }

    @Test fun runtimeReferencesAreBoundedAndDamagedOrForgedReceiptsCannotAuthorizeDeletion() = runBlocking<Unit> {
        val code = code(); val instance = java.util.UUID.randomUUID().toString()
        fun lease() = NativeRuntimeLease(java.util.UUID.randomUUID().toString(), code.packageKey, code.artifact, "fixture:settings", "armeabi-v7a", instance, clock)
        val leases = (1..32).map { lease() }
        database.registryTransaction(write = true) { leases.forEach { insertNativeRuntimeLease(it) } }
        assertEquals(32, store.runtimeLeases().size)
        assertTrue(runCatching { database.registryTransaction(write = true) { insertNativeRuntimeLease(lease()) } }.isFailure)
        val original = leases.first()
        val forged = NativeRuntimeLease(original.nonce, original.packageKey, original.artifact, "different-host", original.abi, original.instance, original.createdAt)
        assertTrue(runCatching { database.registryTransaction(write = true) { releaseNativeRuntimeLease(forged) } }.isFailure)
        assertEquals(32, store.runtimeLeases().size)
        database.registryTransaction(write = true) { execSQL("UPDATE extension_native_runtime_leases SET payload='{}' WHERE nonce=?", arrayOf(original.nonce)) }
        assertTrue(runCatching { store.runtimeLeases() }.isFailure)
        assertTrue(runCatching { store.collectFiles(NativeExtensionFiles(context)) }.isFailure)
    }

    @Test fun configurationChangesRetirePendingConsentAndDamagedBindingsCannotLoad() = runBlocking<Unit> {
        val original = code(); val before = install(original)
        val update = code(8); val offer = offer(update)
        preferences.openStaged(profile, update.packageKey).use { context ->
            val consent = store.approve(store.review(context, offer, update))
            preferences.open(profile, update.packageKey, NativePreferencePurpose.USER_SETTINGS).use {
                it.getSharedPreferences("sdk", 0).edit().putBoolean("choice", true).apply()
            }
            assertTrue(runCatching { store.requireConsent(consent) }.isFailure)
            assertTrue(runCatching { store.commit(consent, NativeProfileDiscovery(profile, update, 0, sources(update))) }.isFailure)
            assertEquals(before.lifecycle, store.parent(original.packageKey)!!.lifecycle)
            store.cancel(consent)
        }
        val owner = sources(original).first().ownerKey
        database.registryTransaction { execSQL("UPDATE extension_native_children SET display_name='changed'") }
        assertTrue(runCatching { store.load(profile, owner) }.isFailure)
    }

    @Test fun repositoryRemovalKeepsApprovedInstalledCodeButCannotAuthorizeNewExecutionReview() = runBlocking<Unit> {
        val code = code(); install(code)
        val owner = sources(code).first().ownerKey; val before = store.load(profile, owner)
        val reviewed = metadata.offer(repository, metadata.page(repo).first().offerKey)
        metadata.remove(repository)
        assertEquals(before.authoritySha256, store.load(profile, owner).authoritySha256)
        preferences.openStaged(profile, code.packageKey).use { context ->
            assertTrue(runCatching { store.review(context, reviewed, code) }.isFailure)
        }
    }

    @Test fun sourceAdmissionCountsWholeBundlesAcrossParentsRatherThanOnlyPackageCount() = runBlocking<Unit> {
        val first = code(); install(first, 128)
        val additional = code(id = "Additional"); val offer = offer(additional)
        preferences.openStaged(profile, additional.packageKey).use { context ->
            val consent = store.approve(store.review(context, offer, additional))
            assertTrue(runCatching { store.commit(consent, NativeProfileDiscovery(profile, additional, 0, sources(additional, 1))) }.isFailure)
            assertNull(store.parent(additional.packageKey)); store.cancel(consent)
        }
        assertEquals(128L, database.registryTransaction { rawQuery(NATIVE_ACTIVE_SOURCE_COUNT, null).use { it.moveToFirst(); it.getLong(0) } })
    }
}
