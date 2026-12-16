package com.anilili.data.library

import android.app.Application
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.reading.ReadingProgressStore
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceGroupStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var store: SourceGroupStore
    private fun ref(id: String = "title", kind: MediaKind = MediaKind.MANGA): MediaRef {
        val bound = MediaSourceRef("quickjs", "repository", "source", id, IdentityProvenance("fixture"))
        return MediaRef(kind, bound.mediaKey(kind), emptyList(), sourceRef = bound)
    }
    private fun library(ref: MediaRef) = LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
        put("ref", storageJson.encodeToJsonElement(ref)); put("title", "Title"); put("savedAt", 1L); put("isAdult", false)
    })
    @Before fun open() {
        context.deleteDatabase("source-groups.db")
        database = MediaDatabase(context, "source-groups.db"); store = SourceGroupStore(database)
        IncognitoMode.init(context); runBlocking { IncognitoMode.set(false) }
    }
    @After fun close() { runBlocking { IncognitoMode.set(false) }; database.close(); context.deleteDatabase("source-groups.db") }

    @Test fun pinnedAdaptationsMatchTheirAttribution() {
        val ports = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("groupPorts").jsonArray.map { it.jsonObject }
        assertEquals(listOf("b34093ce4a37727b16af9098d0337496b5512b805a333a7e02c852a1e83cabaf",
            "89e680f74a73cbcff74d67d42ec00af2888aaee4a92ada0afa5a068983e949e5"),
            ports.map { it.getValue("originalSha256").jsonPrimitive.content })
        ports.forEach { port -> assertEquals(port.getValue("adaptedSha256").jsonPrimitive.content,
            com.anilili.data.extensions.extensionSha256(java.io.File("../" + port.getValue("target").jsonPrimitive.content).readBytes())) }
        val series = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("seriesViewPorts").jsonArray.map { it.jsonObject }
        assertEquals(2, series.size)
        series.forEach { port ->
            assertEquals("361623d141d6c3cf31a2c3a5aaf352d65f95f776dab7169f82dd458471478120", port.getValue("originalSha256").jsonPrimitive.content)
            assertEquals(port.getValue("adaptedSha256").jsonPrimitive.content,
                com.anilili.data.extensions.extensionSha256(java.io.File("../" + port.getValue("target").jsonPrimitive.content).readBytes()))
        }
    }

    @Test fun memberPagingUsesTheOrderedIndexWithoutSortingTheWholeLibrary() {
        val details = database.readableDatabase.rawQuery("EXPLAIN QUERY PLAN SELECT payload FROM group_memberships WHERE profile_id=? AND scope=? AND parent_id=? ORDER BY sort_position,entity_key LIMIT 101",
            arrayOf("profile", "guest", "group")).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(3)) } }
        assertTrue(details.toString(), details.any { it.contains("group_memberships_order") })
        assertFalse(details.toString(), details.any { it.contains("TEMP B-TREE") })
    }

    @Test fun oversizedOrderEditsFailBeforeChangingAnyMembership() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val group = store.create(account, "Large")
        val provenance = IdentityProvenance("x".repeat(128))
        val aliases = List(32) { MediaAlias("anilist:manga", JsonPrimitive(it + 1), false, provenance) }
        var first: MediaRef? = null
        database.transaction("profile") {
            repeat(1200) { index ->
                val source = MediaSourceRef("x".repeat(512), "r".repeat(512), "p".repeat(512), index.toString().padEnd(512, 'i'), provenance)
                val ref = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), aliases, sourceRef = source)
                if (index == 0) first = ref
                put(LocalEntity(LocalCollection.GROUP_MEMBER, buildJsonObject {
                    put("parentId", group.id); put("ref", storageJson.encodeToJsonElement(ref)); put("position", index); put("addedAt", 1L)
                }))
            }
        }
        val revision = database.changes.value
        try { store.moveMember(account, group.id, first!!, 2); fail("Unbounded order edit accepted") } catch (_: IllegalStateException) { }
        assertEquals(revision, database.changes.value)
        assertEquals(first, store.members(account, group.id, limit = 1).single())
    }

    @Test fun fullGroupRejectsAMoveWithoutRemovingTheOriginalMembership() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val full = store.create(account, "Full"); val original = store.create(account, "Original")
        val moving = ref("moving")
        database.transaction("profile") {
            put(library(moving))
            repeat(20_000) { index ->
                val member = legacyAndroidAnimeRef(index + 1)
                put(LocalEntity(LocalCollection.GROUP_MEMBER, buildJsonObject {
                    put("parentId", full.id); put("ref", storageJson.encodeToJsonElement(member)); put("position", index); put("addedAt", 1L)
                }))
            }
        }
        store.add(account, original.id, moving)
        val revision = database.changes.value
        try { store.add(account, full.id, moving); fail("Overfull group accepted a member") }
        catch (error: IllegalStateException) { assertEquals("This group has too many members to edit", error.message) }
        assertEquals(revision, database.changes.value)
        assertEquals(listOf(moving), store.members(account, original.id))
    }

    @Test fun coverResolutionKeepsExactSelectionOrderAgeAndAccountWithoutWriting() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val adult = ref("adult"); val unknown = ref("unknown"); val safe = ref("safe")
        database.transaction("profile") {
            put(LocalEntity(LocalCollection.LIBRARY, JsonObject(library(adult).value + ("isAdult" to JsonPrimitive(true)))))
            put(LocalEntity(LocalCollection.LIBRARY, JsonObject(library(unknown).value + ("isAdult" to JsonNull))))
            put(library(safe))
        }
        val group = store.create(account, "Series")
        listOf(adult, unknown, safe).forEach { store.add(account, group.id, it) }
        val revision = database.changes.value
        assertEquals(safe, store.coverMember(account, group.id, true))
        assertEquals(adult, store.coverMember(account, group.id, false))
        assertEquals(revision, database.changes.value)
        store.cover(account, group.id, unknown)
        assertNull(store.coverMember(account, group.id, true))
        assertEquals(unknown, store.coverMember(account, group.id, false))
        store.cover(account, group.id, safe); store.moveMember(account, group.id, safe, 0)
        assertEquals(safe, store.coverMember(account, group.id, true))
        for (mode in listOf("custom", "unknown", "entry")) {
            database.transaction("profile") {
                val row = entity(LocalCollection.GROUP, group.id)!!
                put(LocalEntity(LocalCollection.GROUP, JsonObject(row.value + buildJsonObject { put("coverMode", mode); put("coverAssetId", "missing") })))
            }
            assertEquals(safe, store.coverMember(account, group.id, true))
        }
        store.cover(account, group.id, adult)
        assertNull(store.coverMember(account, group.id, true))
        store.remove(account, group.id, adult)
        assertEquals(safe, store.coverMember(account, group.id, true))
        database.transaction("profile") { activateBinding(CloudBinding("other-account", "remote")) }
        try { store.coverMember(account, group.id, false); fail("Old account resolved artwork") } catch (_: StaleAccountScopeException) { }
    }

    @Test fun createRenameOrderAndRemoveRoundTripWithoutLosingMemberships() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val first = ref("first"); val second = ref("second"); val third = ref("third")
        database.transaction("profile") { listOf(first, second, third).forEach { put(library(it)) } }
        val group = store.create(account, "  Fate   series  ")
        assertEquals("Fate series", group.name)
        store.add(account, group.id, first); store.add(account, group.id, second); store.add(account, group.id, first)
        store.add(account, group.id, third)
        store.moveMember(account, group.id, second, -5)
        assertEquals(listOf(second, first, third), store.members(account, group.id))
        store.moveMember(account, group.id, second, Int.MAX_VALUE)
        assertEquals(listOf(first, third, second), store.members(account, group.id))
        store.rename(account, group.id, "Renamed")
        assertEquals(listOf(first, third, second), store.members(account, group.id))
        store.remove(account, group.id, third); store.remove(account, group.id, second)
        assertEquals(listOf(first), store.members(account, group.id))
        val other = store.create(account, "Other")
        store.moveGroup(account, other.id, 0)
        assertEquals(listOf(other.id, group.id), store.page(account).map { it.id })
        database.close(); database = MediaDatabase(context, "source-groups.db"); store = SourceGroupStore(database)
        assertEquals("Renamed", store.get(account, group.id)!!.name)
        assertEquals(listOf(first), store.members(account, group.id))
        assertEquals(listOf(other.id), store.page(account, limit = 1).map { it.id })
        assertEquals(listOf(group.id), store.page(account, offset = 1, limit = 1).map { it.id })
        store.remove(account, group.id, first)
        assertNotNull(store.get(account, group.id)); assertTrue(store.members(account, group.id).isEmpty())
    }

    @Test fun exclusiveMovesResetAnEntryCoverAndKeepOtherKindsAndTitlesIntact() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val title = ref(); val movie = ref(kind = MediaKind.MOVIE)
        database.transaction("profile") { put(library(title)); put(library(movie)) }
        val first = store.create(account, "First"); val second = store.create(account, "Second")
        store.add(account, first.id, title); store.add(account, first.id, movie)
        store.cover(account, first.id, title)
        assertEquals("entry", store.get(account, first.id)!!.coverMode)
        assertNotEquals(sourceGroupCoverId(title), sourceGroupCoverId(movie))
        store.add(account, second.id, title)
        assertEquals(setOf(second.id), store.groupsOf(account, title))
        assertEquals(listOf(movie), store.members(account, first.id))
        assertEquals("auto", store.get(account, first.id)!!.coverMode)
        assertNull(store.get(account, first.id)!!.coverAssetId)
        try { store.cover(account, first.id, title); fail("A foreign title became the group cover") } catch (_: IllegalStateException) { }
        store.cover(account, first.id, movie); store.cover(account, first.id, null)
        assertEquals("auto", store.get(account, first.id)!!.coverMode)
        ReadingProgressStore(database).save("profile", title, "unit", 2, 10, false, account = account)
        store.delete(account, second.id)
        assertNull(store.get(account, second.id)); assertTrue(store.groupsOf(account, title).isEmpty())
        assertEquals(2, ReadingProgressStore(database).get("profile", title, "unit")!!.position)
        database.transaction("profile") { assertEquals(library(title), entity(LocalCollection.LIBRARY, library(title).key)) }
    }

    @Test fun creatingFromATitleAssignsItExclusivelyInOneCommitWithoutChangingTitleOrProgress() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val title = ref()
        database.transaction("profile") { put(library(title)) }
        ReadingProgressStore(database).save("profile", title, "unit", 2, 10, false, account = account)
        val original = store.create(account, "Original", title)
        store.cover(account, original.id, title)
        val revision = database.changes.value
        val made = store.create(account, "New series", title)
        assertEquals(revision + 1, database.changes.value)
        assertEquals(listOf(title), store.members(account, made.id))
        assertEquals(setOf(made.id), store.groupsOf(account, title))
        assertNotNull(store.get(account, original.id)); assertTrue(store.members(account, original.id).isEmpty())
        assertEquals("auto", store.get(account, original.id)!!.coverMode)
        assertEquals(2, ReadingProgressStore(database).get("profile", title, "unit")!!.position)
        database.transaction("profile") { assertEquals(library(title), entity(LocalCollection.LIBRARY, library(title).key)) }
    }

    @Test fun failedCreateAndAssignKeepsTheOriginalGroupCoverAndOutboxWithoutAnEmptyNewGroup() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); put(library(ref())) }
        val account = database.accountScope("profile")
        val original = store.create(account, "Original", ref()); store.cover(account, original.id, ref())
        val before = database.transaction("profile") { outbox() }; val revision = database.changes.value
        database.writableDatabase.execSQL("CREATE TRIGGER reject_new_membership BEFORE INSERT ON group_memberships BEGIN SELECT RAISE(ABORT,'fixture'); END")
        try { store.create(account, "Failed", ref()); fail("Partial creation committed") } catch (_: android.database.sqlite.SQLiteException) { }
        database.writableDatabase.execSQL("DROP TRIGGER reject_new_membership")
        try { store.create(account, "Missing title", ref("missing")); fail("Missing title created a group") } catch (_: IllegalStateException) { }
        assertEquals(revision, database.changes.value)
        assertEquals(listOf(original.id), store.page(account).map { it.id })
        assertEquals(listOf(ref()), store.members(account, original.id))
        assertEquals(sourceGroupCoverId(ref()), store.get(account, original.id)!!.coverAssetId)
        database.transaction("profile") { assertEquals(before, outbox()) }
    }

    @Test fun purgeDropsOnlyAnEmptiedGroupAndNeverDeletesTitleData() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val first = ref("first"); val second = ref("second")
        database.transaction("profile") { put(library(first)); put(library(second)) }
        val group = store.create(account, "Series")
        store.add(account, group.id, first); store.add(account, group.id, second)
        store.purgeTitle(account, first)
        assertEquals(listOf(second), store.members(account, group.id))
        store.purgeTitle(account, second)
        assertNull(store.get(account, group.id))
        database.transaction("profile") { assertEquals(2, entities(LocalCollection.LIBRARY).size) }
    }

    @Test fun aFailedMoveRollsBackBothGroupsTheCoverAndTheirOutbox() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); put(library(ref())) }
        val account = database.accountScope("profile")
        val first = store.create(account, "First"); val second = store.create(account, "Second")
        store.add(account, first.id, ref()); store.cover(account, first.id, ref())
        val before = database.transaction("profile") { outbox() }
        database.writableDatabase.execSQL("CREATE TRIGGER reject_group_move BEFORE INSERT ON group_memberships BEGIN SELECT RAISE(ABORT,'fixture'); END")
        try { store.add(account, second.id, ref()); fail("Partial group move committed") } catch (_: android.database.sqlite.SQLiteException) { }
        assertEquals(setOf(first.id), store.groupsOf(account, ref()))
        assertEquals(sourceGroupCoverId(ref()), store.get(account, first.id)!!.coverAssetId)
        assertTrue(store.members(account, second.id).isEmpty())
        database.transaction("profile") { assertEquals(before, outbox()) }
    }

    @Test fun explicitPrivateEditsRemainScopedAndValidateNamesAndMemberships() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        IncognitoMode.set(true)
        database.transaction("profile") { put(library(ref())) }
        val group = store.create(account, "Local")
        store.add(account, group.id, ref())
        assertEquals(listOf(ref()), store.members(account, group.id))
        store.ungroup(account, ref())
        assertTrue(store.groupsOf(account, ref()).isEmpty())
        assertNotNull(store.get(account, group.id))
        store.add(account, group.id, ref())
        for (name in listOf("", "local", "bad\u0000name")) {
            try { store.create(account, name); fail("Invalid or duplicate group accepted") } catch (_: IllegalArgumentException) { }
        }
        try { store.add(account, group.id, ref("not-in-library")); fail("Missing title grouped") } catch (_: IllegalStateException) { }
        assertTrue(store.page(database.accountScope("other-profile")).isEmpty())
        database.transaction("profile") { activateBinding(CloudBinding("new-account", "remote")) }
        try { store.add(account, group.id, ref()); fail("Retired account changed a group") } catch (_: StaleAccountScopeException) { }
        assertTrue(store.page(database.accountScope("profile")).isEmpty())
    }

    @Test fun schemaSevenUpgradePreservesPayloadMembershipOrderAndOutbox() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); put(library(ref("first"))); put(library(ref("second"))) }
        val account = database.accountScope("profile")
        val before = database.transaction("profile") { outbox() }
        val parent = LocalEntity(LocalCollection.GROUP, buildJsonObject { put("id", "legacy"); put("name", "Existing"); put("createdAt", 1L) })
        val members = listOf(ref("first") to 9, ref("second") to 1).map { (ref, position) -> LocalEntity(LocalCollection.GROUP_MEMBER, buildJsonObject {
            put("parentId", parent.key); put("ref", storageJson.encodeToJsonElement(ref)); put("position", position); put("addedAt", 1L)
        }) }
        val db = database.writableDatabase
        db.execSQL("DROP TABLE group_memberships"); db.execSQL("DROP TABLE groups")
        db.execSQL("DROP TABLE anime_local")
        for ((table, foreign) in listOf("groups" to "", "group_memberships" to ", FOREIGN KEY(profile_id,scope,parent_id) REFERENCES groups(profile_id,scope,entity_key) ON DELETE CASCADE")) {
            db.execSQL("CREATE TABLE $table (profile_id TEXT NOT NULL,scope TEXT NOT NULL,entity_key TEXT NOT NULL,kind TEXT,media_key TEXT,parent_id TEXT,payload TEXT NOT NULL,updated_at INTEGER NOT NULL,PRIMARY KEY(profile_id,scope,entity_key)$foreign)")
            db.execSQL("CREATE INDEX ${table}_media ON $table(profile_id,scope,kind,media_key)")
        }
        for (row in listOf(parent) + members) db.execSQL("INSERT INTO ${row.collection.table}(profile_id,scope,entity_key,kind,media_key,parent_id,payload,updated_at) VALUES(?,?,?,?,?,?,?,?)",
            arrayOf<Any?>("profile", account.binding!!.scope, row.key, row.ref?.kind?.name, row.ref?.mediaKey, row.parentId, row.value.toString(), 1L))
        db.execSQL("DROP TABLE tracker_work_review")
        db.version = 7
        database.close(); database = MediaDatabase(context, "source-groups.db"); store = SourceGroupStore(database)
        assertEquals(com.anilili.data.storage.MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        assertEquals(listOf(ref("second"), ref("first")), store.members(account, parent.key))
        assertEquals("Existing", store.get(account, parent.key)!!.name)
        database.transaction("profile") { assertEquals(before, outbox()); assertEquals(2, entities(LocalCollection.LIBRARY).size) }
        store.rename(account, parent.key, "Still here")
        assertEquals(2, store.members(account, parent.key).size)
        store.moveMember(account, parent.key, ref("first"), 0)
        assertEquals(listOf(ref("first"), ref("second")), store.members(account, parent.key))
    }
}
