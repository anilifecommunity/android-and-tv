package com.anilili.data.storage

import android.app.Application
import com.anilili.data.library.*
import com.anilili.data.model.*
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
class LegacyListProjectionTest {
    private lateinit var database: MediaDatabase
    private val name = "list-projection.db"
    private val cards = listOf(WatchlistEntry(42, "List title", null, "OVA", 44, 99), WatchlistEntry(-42, "Native title", null, addedAt = 88))
    private val history = HistoryEntry(42, "History", null, 2.5, provider = "chosen", category = "sub", positionMs = 123, durationMs = 456)
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf(
            "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", cards, 20))),
            "history" to storageJson.encodeToString(listOf(history)),
        )))
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private fun library(ref: MediaRef, title: String) = LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
        put("ref", storageJson.encodeToJsonElement(ref)); put("title", title)
    })

    @Test fun actualTypedEditorAddRemoveAndRenameUseCanonicalMembershipAndRetainOtherKinds() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val lists = SourceListStore(database)
        val id = lists.page(account).single().id
        val manga = MediaRef(MediaKind.MANGA, "al-700", listOf(MediaAlias("anilist:manga", JsonPrimitive(700), true, IdentityProvenance("fixture"))))
        val origin = MediaSourceRef("quickjs", "repo", "provider", "item", IdentityProvenance("fixture"))
        val foreign = MediaRef(MediaKind.ANIME, origin.mediaKey(MediaKind.ANIME), emptyList(), sourceRef = origin)
        val refs = listOf(legacyAndroidAnimeRef(99), legacyAndroidAnimeRef(-88), manga, foreign)
        database.transaction("profile") { refs.forEachIndexed { index, ref -> put(library(ref, "Added $index")) } }
        lists.setMember(account, id, legacyAndroidAnimeRef(42), false)
        refs.forEach { lists.setMember(account, id, it, true) }
        lists.rename(account, id, "Renamed")
        val revision = database.changes.value
        database.transaction("profile") {
            val projected = legacyLibraryState().customLists.single()
            assertEquals("Renamed", projected.name); assertEquals(20L, projected.createdAt)
            assertEquals(listOf(99, -42, -88), projected.entries.map { it.anilistId })
            assertEquals(cards.last(), projected.entries[1])
            assertEquals(listOf("Added 0", "Added 1"), listOf(projected.entries.first().title, projected.entries.last().title))
            assertEquals(listOf(history), legacyLibraryState().history)
            assertNull(entity(LocalCollection.ANIME_LOCAL, "member:$id:42")) // Both editor paths now remove the annotation.
        }
        assertEquals(revision, database.changes.value)
        assertEquals(5L, lists.count(account, id))
        assertTrue(lists.members(account, id).containsAll(listOf(manga, foreign)))
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") { assertEquals(listOf(99, -42, -88), legacyLibraryState().customLists.single().entries.map { it.anilistId }) }
        SourceListStore(database).delete(account, id)
        database.transaction("profile") {
            assertTrue(legacyLibraryState().customLists.isEmpty()); assertEquals(listOf(history), legacyLibraryState().history)
            assertNotNull(entity(LocalCollection.LIBRARY, "MANGA:al-700"))
        }
    }

    @Test fun canonicalMembersBeyondOnePageAreNotLostAndRetainedCardsKeepTheirMetadata() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val id = SourceListStore(database).page(account).single().id
        database.transaction("profile") {
            for (number in 1000..2000) {
                val ref = legacyAndroidAnimeRef(number)
                put(library(ref, "Title $number"))
                put(LocalEntity(LocalCollection.LIST_MEMBER, buildJsonObject {
                    put("parentId", id); put("ref", storageJson.encodeToJsonElement(ref))
                    put("position", number); put("addedAt", number)
                }))
            }
        }
        val revision = database.changes.value
        database.transaction("profile") {
            val projected = legacyLibraryState().customLists.single()
            assertEquals(1003, projected.entries.size); assertEquals(cards, projected.entries.take(2))
            assertEquals((1000..2000).toList(), projected.entries.drop(2).map { it.anilistId })
            assertEquals(2000L, projected.entries.last().addedAt)
        }
        assertEquals(revision, database.changes.value)
    }
}
