package com.anilili.data.backup

import android.app.Application
import com.anilili.data.library.HistoryEntry
import com.anilili.data.model.*
import com.anilili.data.reading.*
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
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
class MediaBackupTest {
    private lateinit var database: MediaDatabase
    private val evidence = IdentityProvenance("backup-test")
    private val profile = "phone-profile"
    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        context.getDatabasePath("backup.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "backup.db")
    }
    @After fun close() {
        database.close()
        RuntimeEnvironment.getApplication().deleteDatabase("backup.db")
    }
    private fun source(kind: MediaKind) = MediaSourceRef("native", "repo", "provider", "title-${kind.name}", evidence).let {
        MediaRef(kind, it.mediaKey(kind), emptyList(), sourceRef = it)
    }
    private fun row(collection: LocalCollection, vararg fields: Pair<String, JsonElement>) = LocalEntity(collection, JsonObject(fields.toMap()))
    private fun ref(ref: MediaRef) = "ref" to storageJson.encodeToJsonElement(ref)
    private suspend fun snapshot() = database.transaction(profile) { exportMediaBackup(accountScope()) }

    @Test fun mixedKindsExactPositionsAndLogicalListControlsSurviveTheVersionTwoFile() = runBlocking<Unit> {
        database.importLegacyProfile(profile, captureLegacyMedia(mapOf("history" to legacyJson.encodeToString(listOf(
            HistoryEntry(42, "Anime", null, 2.5, provider = "auto", category = "sub", positionMs = 321, durationMs = 800,
                watchedEpisodes = setOf(1.0), unwatchedEpisodes = setOf(2.0), inferredWatchedBefore = 1000.0),
        )))))
        val novel = source(MediaKind.NOVEL)
        val comic = source(MediaKind.COMIC)
        val revision = "text-sha256-" + "a".repeat(64)
        val page = "image-sha256-" + "b".repeat(64)
        database.transaction(profile) {
            for (kind in MediaKind.entries) {
                val media = source(kind)
                put(row(LocalCollection.LIBRARY, ref(media), "title" to JsonPrimitive(kind.name), "poster" to JsonPrimitive("https://private.example/art?token=secret"),
                    "status" to JsonPrimitive("CURRENT"), "score" to JsonPrimitive(8.0)))
            }
            put(row(LocalCollection.LIST, "id" to JsonPrimitive("mixed-list"), "name" to JsonPrimitive("Mixed comics"), "position" to JsonPrimitive(5)))
            put(row(LocalCollection.LIST_MEMBER, "parentId" to JsonPrimitive("mixed-list"), ref(comic), "position" to JsonPrimitive(7)))
            put(row(LocalCollection.LOCAL_SETTING, "key" to JsonPrimitive(listKindsSettingKey(profile, "guest", "mixed-list")),
                "value" to JsonArray(listOf(JsonPrimitive("MANGA"), JsonPrimitive("COMIC")))))
            put(row(LocalCollection.GROUP, "id" to JsonPrimitive("group-one"), "name" to JsonPrimitive("Group"), "coverAssetId" to JsonPrimitive("local-cover")))
            put(row(LocalCollection.GROUP_MEMBER, "parentId" to JsonPrimitive("group-one"), ref(novel), "position" to JsonPrimitive(2)))
        }
        val account = database.accountScope(profile)
        ReadingProgressStore(database).save(profile, novel, "chapter-one", 650, 1000, false, 123, revision,
            account = account, novelImageAnchor = imageReadingAnchor(page, .4))
        ReadingProgressStore(database).save(profile, comic, "chapter-two", 7, 20, false, account = account, pageFraction = .3, pageId = page)
        ReaderPreferencesStore(database).set(profile, "brightness", JsonPrimitive(.6))
        ReaderPreferencesStore(database).set(profile, "fitMode", JsonPrimitive("width"), comic)
        val exported = snapshot()
        val restored = AppBackup.decode(AppBackup.encode(BackupDocument(version = 2, media = exported))).media!!
        assertEquals(exported, restored)
        val prepared = restored.prepare()
        assertEquals(MediaKind.entries.toSet(), prepared.rows.mapNotNull { it.ref?.kind }.toSet())
        assertTrue(prepared.rows.filter { it.collection == LocalCollection.LIBRARY && it.ref?.sourceRef != null }
            .all { it.value["status"] == JsonPrimitive("CURRENT") && it.value["score"] == JsonPrimitive(8.0) })
        assertEquals(listOf(BackupListKinds("mixed-list", listOf(MediaKind.MANGA, MediaKind.COMIC))), restored.listKinds)
        val text = AppBackup.encode(BackupDocument(version = 2, media = restored))
        assertFalse(text.contains("private.example")); assertFalse(text.contains("local-cover"))
        assertFalse(text.contains(listKindsSettingKey(profile, "guest", "mixed-list")))
        val exact = prepared.rows.single { it.collection == LocalCollection.READING_POSITION && it.ref == novel }
        assertEquals(JsonPrimitive(imageReadingAnchor(page, .4)), exact.value["novelImageAnchor"])
        assertEquals(JsonPrimitive(revision), exact.value["novelTextRevision"])
        assertTrue(prepared.rows.any { it.collection == LocalCollection.LOCAL_SETTING && it.key.startsWith("readerFit-") })
        assertTrue(prepared.rows.any { it.value["legacyWatchedBefore"] == JsonPrimitive("1000") })
        assertTrue(prepared.rows.any { it.value["unitId"] == JsonPrimitive("legacy-episode:2.5") && it.value["positionMs"] == JsonPrimitive(321L) })
    }

    @Test fun privateQueuesAndFutureReaderFieldsNeverLeaveTheDevice() = runBlocking<Unit> {
        database.importLegacyProfile(profile, captureLegacyMedia(emptyMap<String, Any?>()))
        database.transaction(profile) {
            put(legacyLocalRow("tracker-owner") { put("identity", "guest") })
            put(legacyLocalRow("pending", 42) { put("position", 0) })
            put(legacyLocalRow("progress-delivery") {
                put("eventId", "00000000-0000-0000-0000-000000000001"); put("service", "MAL")
                put("identity", "a".repeat(64)); put("state", "PENDING"); put("attempts", 0)
            })
            put(row(LocalCollection.LOCAL_SETTING, "key" to JsonPrimitive("readerPreferences"), "value" to JsonPrimitive(
                """{"defaults":{"fontSize":20,"futurePrivateKey":"secret"},"session":"private"}""")))
        }
        val text = AppBackup.encode(BackupDocument(version = 2, media = snapshot()))
        for (privateValue in listOf("tracker-owner", "progress-delivery", "futurePrivateKey", "secret", "private", "\"pending\""))
            assertFalse(privateValue, text.contains(privateValue))
        assertTrue(text.contains("fontSize"))
    }

    @Test fun malformedOrPrivateRowsAndOrphanMembershipsFailBeforeAnyWrite() = runBlocking<Unit> {
        val comic = source(MediaKind.COMIC)
        val member = row(LocalCollection.LIST_MEMBER, "parentId" to JsonPrimitive("missing"), ref(comic))
        val examples = listOf(
            MediaBackup(listOf(BackupMediaRow(member.collection.name, member.value))),
            MediaBackup(listOf(BackupMediaRow("SOURCE_BINDING", JsonObject(emptyMap())))),
            MediaBackup(listOf(BackupMediaRow("ANIME_LOCAL", legacyLocalRow("tracker-owner") { put("identity", "guest") }.value))),
            MediaBackup(listOf(BackupMediaRow("LOCAL_SETTING", buildJsonObject {
                put("key", "readerPreferences"); put("value", """{"defaults":{"privateToken":"secret"}}""")
            }))),
            MediaBackup(listKinds = listOf(BackupListKinds("missing", listOf(MediaKind.COMIC)))),
        )
        val revision = database.changes.value
        for (media in examples) assertTrue(runCatching { AppBackup.decode(AppBackup.encode(BackupDocument(version = 2, media = media))) }.isFailure)
        assertEquals(revision, database.changes.value)
        assertTrue(snapshot().rows.isEmpty())
    }

    @Test fun duplicateRecordsAndWrongReaderTypesAreRejectedAsACompleteFile() {
        val title = row(LocalCollection.LIBRARY, ref(source(MediaKind.TV)), "title" to JsonPrimitive("Series"))
        val row = BackupMediaRow(title.collection.name, title.value)
        assertTrue(runCatching { MediaBackup(listOf(row, row)).prepare() }.isFailure)
        val badReader = BackupMediaRow("LOCAL_SETTING", buildJsonObject {
            put("key", "readerPreferences"); put("value", """{"defaults":{"brightness":"0.6"}}""")
        })
        assertTrue(runCatching { MediaBackup(listOf(badReader)).prepare() }.isFailure)
    }

    @Test fun nativeRestoreRekeysListKindsPreservesExactNovelResumeAndRollsBackWithItsOutbox() = runBlocking<Unit> {
        val novel = source(MediaKind.NOVEL)
        database.transaction(profile) {
            put(row(LocalCollection.LIBRARY, ref(novel), "title" to JsonPrimitive("Saved novel")))
            put(row(LocalCollection.LIST, "id" to JsonPrimitive("reading"), "name" to JsonPrimitive("Reading"), "createdAt" to JsonPrimitive(10L)))
            put(row(LocalCollection.LIST_MEMBER, "parentId" to JsonPrimitive("reading"), ref(novel), "position" to JsonPrimitive(1)))
            put(row(LocalCollection.LOCAL_SETTING, "key" to JsonPrimitive(listKindsSettingKey(profile, "guest", "reading")),
                "value" to JsonArray(listOf(JsonPrimitive("NOVEL")))))
        }
        val revision = "text-sha256-" + "c".repeat(64)
        ReadingProgressStore(database).save(profile, novel, "chapter", 670, 1000, false, 321, revision)
        val media = snapshot().prepare()
        val destination = "tv-profile"
        val binding = CloudBinding("account", "remote-profile")
        database.transaction(destination) { activateBinding(binding) }
        val plan = database.transaction(destination) { prepareMediaRestore(accountScope(), media, BackupTitlePolicy.KEEP_DEVICE) }
        assertEquals(1, plan.preview.newTitles)
        val before = database.changes.value
        assertTrue(runCatching {
            database.transaction(destination) { applyMediaRestore(plan); throw java.io.IOException("Simulated interrupted transaction") }
        }.isFailure)
        assertEquals(before, database.changes.value)
        database.transaction(destination) {
            assertTrue(entities(LocalCollection.LIBRARY).isEmpty()); assertTrue(outbox().isEmpty())
            assertNull(entity(LocalCollection.LOCAL_SETTING, listKindsSettingKey(destination, binding.scope, "reading")))
        }
        database.transaction(destination) { applyMediaRestore(plan) }
        database.close()
        database = MediaDatabase(RuntimeEnvironment.getApplication(), "backup.db")
        assertEquals(670 to 321, ReadingProgressStore(database).novelResume(destination, novel, "chapter", revision))
        database.transaction(destination) {
            assertNotNull(entity(LocalCollection.LOCAL_SETTING, listKindsSettingKey(destination, binding.scope, "reading")))
            assertNull(entity(LocalCollection.LOCAL_SETTING, listKindsSettingKey(profile, "guest", "reading")))
            assertTrue(outbox().any { it.collection == LocalCollection.PROGRESS })
            assertTrue(outbox().all { it.collection.portable })
        }
    }

    @Test fun conflictPolicyChoosesOneCompleteTitleAndStalePreviewsCannotOverwritePlayback() = runBlocking<Unit> {
        val comic = source(MediaKind.COMIC)
        database.transaction(profile) { put(row(LocalCollection.LIBRARY, ref(comic), "title" to JsonPrimitive("Comic"))) }
        val store = ReadingProgressStore(database)
        store.save(profile, comic, "chapter", 3, 20, false)
        val backup = snapshot().prepare()
        store.save(profile, comic, "chapter", 11, 20, false)
        val keep = database.transaction(profile) { prepareMediaRestore(accountScope(), backup, BackupTitlePolicy.KEEP_DEVICE) }
        assertEquals(1, keep.preview.existingTitles)
        database.transaction(profile) { applyMediaRestore(keep) }
        assertEquals(11, store.get(profile, comic, "chapter")!!.position)
        val replace = database.transaction(profile) { prepareMediaRestore(accountScope(), backup, BackupTitlePolicy.USE_BACKUP) }
        store.save(profile, comic, "chapter", 13, 20, false)
        assertTrue(runCatching { database.transaction(profile) { applyMediaRestore(replace) } }.isFailure)
        assertEquals(13, store.get(profile, comic, "chapter")!!.position)
        val fresh = database.transaction(profile) { prepareMediaRestore(accountScope(), backup, BackupTitlePolicy.USE_BACKUP) }
        database.transaction(profile) { applyMediaRestore(fresh) }
        assertEquals(3, store.get(profile, comic, "chapter")!!.position)
        val wrongAccount = database.transaction("different-profile") { runCatching { applyMediaRestore(fresh) } }
        assertTrue(wrongAccount.isFailure)
    }

    @Test fun sameNamedListsKeepStableIdsAndPreviewTheRenamedIncomingList() = runBlocking<Unit> {
        database.transaction(profile) {
            put(row(LocalCollection.LIST, "id" to JsonPrimitive("device-list"), "name" to JsonPrimitive("Favourites")))
        }
        val incoming = MediaBackup(listOf(BackupMediaRow("LIST", buildJsonObject {
            put("id", "backup-list"); put("name", "Favourites"); put("createdAt", 10L)
        }), BackupMediaRow("ANIME_LOCAL", legacyLocalRow("list-alias", parentId = "backup-list") {
            put("name", "Favourites"); put("position", 0)
        }.value))).prepare()
        val plan = database.transaction(profile) { prepareMediaRestore(accountScope(), incoming, BackupTitlePolicy.KEEP_DEVICE) }
        assertEquals(listOf("Favourites (restored 1)"), plan.preview.renamedLists)
        database.transaction(profile) {
            applyMediaRestore(plan)
            assertEquals(JsonPrimitive("Favourites"), entity(LocalCollection.LIST, "device-list")!!.value["name"])
            assertEquals(JsonPrimitive("Favourites (restored 1)"), entity(LocalCollection.LIST, "backup-list")!!.value["name"])
            assertEquals(JsonPrimitive("Favourites (restored 1)"), animeLocalRoleRows("list-alias").single().value["name"])
        }
    }
}
