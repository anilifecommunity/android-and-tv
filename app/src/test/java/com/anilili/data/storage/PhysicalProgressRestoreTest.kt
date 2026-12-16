package com.anilili.data.storage

import android.app.Application
import com.anilili.data.backup.*
import com.anilili.data.library.*
import com.anilili.data.model.*
import com.anilili.data.reading.*
import java.io.IOException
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class PhysicalProgressRestoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val name = "physical-restore.db"
    private val profile = "one"
    private lateinit var database: MediaDatabase
    private fun ref(kind: MediaKind, id: String): MediaRef {
        val source = MediaSourceRef("js", "fixture-repo", "fixture-source", id, IdentityProvenance("fixture"))
        return MediaRef(kind, source.mediaKey(kind), emptyList(), sourceRef = source)
    }
    private suspend fun add(media: MediaRef) = database.transaction(profile) {
        put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(media)); put("title", "Fixture title")
        }))
    }
    @Before fun open() {
        context.getDatabasePath(name).parentFile!!.mkdirs(); database = MediaDatabase(context, name)
        com.anilili.data.privacy.IncognitoMode.init(context)
        runBlocking { com.anilili.data.privacy.IncognitoMode.set(false) }
    }
    @After fun close() { database.close(); context.deleteDatabase(name) }

    @Test fun videoRestoreRejectsAnOldClockAfterReopenButKeepsUnrelatedPlaybackAndPrivateMetadataLocal() = runBlocking<Unit> {
        val media = ref(MediaKind.MOVIE, "adopted"); val other = ref(MediaKind.TV, "unrelated")
        add(media)
        val account = database.accountScope(profile)
        var store = VideoProgressStore(database)
        val origin = store.captureProgressOrigin(account)
        store.save(account, media, "episode:1", 10_000, 100_000, false, origin = origin)
        val backup = database.transaction(profile) { exportMediaBackup(accountScope()).prepare() }
        add(other)
        store.save(account, media, "episode:1", 40_000, 100_000, false, origin = origin)
        val plan = database.transaction(profile) { prepareMediaRestore(accountScope(), backup, BackupTitlePolicy.USE_BACKUP) }
        val before = database.physicalProgressChanges.value
        database.transaction(profile) { applyMediaRestore(plan) }
        assertEquals(before + 1, database.physicalProgressChanges.value)
        database.close(); database = MediaDatabase(context, name); store = VideoProgressStore(database)
        try { store.save(account, media, "episode:1", 80_000, 100_000, false, origin = origin); fail("Old clock overwrote restore") }
        catch (_: StalePhysicalProgressException) {}
        assertEquals(10_000L, store.get(account, media, "episode:1")!!.positionMs)
        store.save(account, other, "episode:2", 25_000, 100_000, false, origin = origin)
        assertEquals(25_000L, store.get(account, other, "episode:2")!!.positionMs)
        val fresh = store.captureProgressOrigin(account)
        assertEquals(origin.generation + 1, fresh.generation)
        store.save(account, media, "episode:1", 15_000, 100_000, false, origin = fresh)
        assertEquals(15_000L, store.get(account, media, "episode:1")!!.positionMs)
        database.transaction(profile) {
            val exported = exportMediaBackup(accountScope())
            val encoded = storageJson.encodeToString(MediaBackup.serializer(), exported)
            assertFalse(encoded.contains("physicalGeneration-")); assertFalse(encoded.contains("physicalFloor-"))
            assertTrue(outbox().none { it.value?.toString()?.contains("physicalFloor-") == true })
        }
    }

    @Test fun failedRestoreRollsBackEpochAndKeepDeviceDoesNotRetireItsExistingTitle() = runBlocking<Unit> {
        val media = ref(MediaKind.TV, "series"); add(media)
        val account = database.accountScope(profile); val store = VideoProgressStore(database)
        val old = store.captureProgressOrigin(account)
        val backup = database.transaction(profile) { exportMediaBackup(accountScope()).prepare() }
        val plan = database.transaction(profile) { prepareMediaRestore(accountScope(), backup, BackupTitlePolicy.USE_BACKUP) }
        val before = database.physicalProgressChanges.value
        try { database.transaction(profile) { applyMediaRestore(plan); throw IOException("Fixture rollback") }; fail("Restore committed") }
        catch (_: IOException) {}
        assertEquals(before, database.physicalProgressChanges.value)
        assertEquals(old.generation, store.captureProgressOrigin(account).generation)
        database.transaction(profile) { applyMediaRestore(prepareMediaRestore(accountScope(), backup, BackupTitlePolicy.KEEP_DEVICE)) }
        assertEquals(before, database.physicalProgressChanges.value)
        store.save(account, media, "episode:1", 30_000, 100_000, false, origin = old)
        assertEquals(30_000L, store.get(account, media, "episode:1")!!.positionMs)
    }

    @Test fun restoredNovelAndComicPositionsRejectOldActorsWithoutBlockingFreshReadersOrAnotherProfile() = runBlocking<Unit> {
        val novel = ref(MediaKind.NOVEL, "novel"); val comic = ref(MediaKind.COMIC, "comic")
        add(novel); add(comic)
        val account = database.accountScope(profile); val store = ReadingProgressStore(database)
        val old = store.captureProgressOrigin(account)
        val revision = "text-sha256-" + "a".repeat(64)
        store.save(profile, novel, "chapter:1", 100, 1000, false, textOffset = 17, textRevision = revision, account = account, origin = old)
        store.save(profile, comic, "chapter:1", 1, 10, false, account = account, origin = old)
        val backup = database.transaction(profile) { exportMediaBackup(accountScope()).prepare() }
        database.transaction(profile) { applyMediaRestore(prepareMediaRestore(accountScope(), backup, BackupTitlePolicy.USE_BACKUP)) }
        for (media in listOf(novel, comic)) {
            assertFalse(store.isProgressCurrent(profile, media, old))
            try { store.save(profile, media, "chapter:1", 8, if (media.kind == MediaKind.NOVEL) 1000 else 10, false, account = account, origin = old); fail("Stale reader saved") }
            catch (_: StalePhysicalProgressException) {}
        }
        assertEquals(100 to 17, store.novelResume(profile, novel, "chapter:1", revision))
        val fresh = store.captureProgressOrigin(account)
        store.save(profile, comic, "chapter:1", 3, 10, false, account = account, origin = fresh)
        assertEquals(3, store.get(profile, comic, "chapter:1")!!.position)
        database.transaction("another") { assertEquals(0L, physicalProgressOrigin().generation); requirePhysicalProgress(null, comic.target) }
    }
}
