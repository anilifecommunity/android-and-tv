package com.anilili.data.profiles

import android.app.Application
import android.content.Context
import com.anilili.data.extensions.*
import com.anilili.data.library.SourceLibraryStore
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.reading.ReadingPosition
import com.anilili.data.reading.ReadingProgressStore
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ProfileMediaAdoptionTest {
    @Test fun firstLocalProfileKeepsSavedSourceAuthorityAndExactPositions() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        context.getDatabasePath("profile-adoption.db").parentFile!!.mkdirs()
        var database = MediaDatabase(context, "profile-adoption.db")
        IncognitoMode.init(context); IncognitoMode.set(false)
        try {
            Profiles.init(context)
            assertNull(Profiles.activeId.value)
            val source = InstalledExtensionSource("a".repeat(64), "https://repository.example/", "quickjs:fixture",
                "Fixture", "1", 1, "b".repeat(64), 1, true, null)
            val bound = MediaSourceRef("quickjs", "origin-${extensionSha256(source.baseUrl.toByteArray())}", "fixture",
                extensionSha256("title".toByteArray()), IdentityProvenance("fixture"))
            val ref = MediaRef(MediaKind.MANGA, bound.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = bound)
            val item = SourceMediaItem("default", "c".repeat(64), ref, "https://provider.example/title?token=private-fixture",
                "Saved title", null, null, null, emptyList(), null, false, null, null, null, null, null, emptyList())
            val before = database.accountScope("default")
            SourceLibraryStore(context, database).save(before, source, item, "PLANNING")
            ReadingProgressStore(database).save("default", ref, "chapter-12.5", 3, 10, false)
            val video = MediaRef(MediaKind.TV, bound.mediaKey(MediaKind.TV), emptyList(), sourceRef = bound)
            VideoProgressStore(database).save(before, video, "episode-2", 12_345, 100_000, false, 85)

            val first = Profiles.createFirst("First viewer", null, 2)
            assertEquals(before, database.accountScope(first.id))
            assertEquals(first.id, Profiles.activeId.value)
            val second = requireNotNull(Profiles.add("Second viewer", null, 3))
            assertNotEquals(first.id, second.id)
            val profiles = Profiles.profiles.value
            assertThrows(IllegalStateException::class.java) { Profiles.createFirst("Replacement", null, 0) }
            assertEquals(profiles, Profiles.profiles.value)
            assertEquals(first.id, Profiles.activeId.value)
            val preferences = context.getSharedPreferences("anilili_profiles", Context.MODE_PRIVATE)
            assertTrue(preferences.edit().commit())
            assertEquals(first.id, preferences.getString("active", null))
            assertEquals(profiles, storageJson.decodeFromString(ListSerializer(LocalProfile.serializer()), preferences.getString("profiles", null)!!))

            database.close(); database = MediaDatabase(context, "profile-adoption.db")
            val saved = SourceLibraryStore(context, database).open(database.accountScope(first.id), ref)!!
            assertEquals(source.ownerKey, saved.ownerKey)
            assertEquals(item.locator, saved.item.locator)
            assertEquals(item.ref, saved.item.ref)
            assertEquals(ReadingPosition(3, 10), ReadingProgressStore(database).get(first.id, ref, "chapter-12.5"))
            assertEquals(VideoPosition(12_345, 100_000, false), VideoProgressStore(database).get(database.accountScope(first.id), video, "episode-2"))
            database.transaction(second.id) {
                assertTrue(entities(LocalCollection.LIBRARY).isEmpty())
                assertTrue(entities(LocalCollection.READING_POSITION).isEmpty())
                assertTrue(entities(LocalCollection.PROGRESS).isEmpty())
                assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty())
            }
        } finally {
            database.close(); context.deleteDatabase("profile-adoption.db"); IncognitoMode.set(false)
        }
    }

}
