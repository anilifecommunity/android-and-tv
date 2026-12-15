package com.anilili.data.profiles

import android.app.Application
import android.net.Uri
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ProfilePictureRemovalTest {
    @Test fun explicitRemovalDoesNotWaitForCacheGraceOrRemoveSharedAndExternalPictures() {
        val context = RuntimeEnvironment.getApplication()
        val root = File(context.filesDir, "profile_pictures").apply { mkdirs() }
        val photo = File(root, "${UUID.randomUUID()}.jpg").apply { writeText("fixture") }
        val url = Uri.fromFile(photo).toString()
        ProfilePictures.removeOwned(context, url, listOf(url))
        assertTrue(photo.exists())
        ProfilePictures.removeOwned(context, url, emptyList())
        assertFalse(photo.exists())
        ProfilePictures.removeOwned(context, url, emptyList())
        val original = File(context.filesDir, "${UUID.randomUUID()}.jpg").apply { writeText("original") }
        ProfilePictures.removeOwned(context, Uri.fromFile(original).toString(), emptyList())
        ProfilePictures.removeOwned(context, "https://example.com/picture.jpg", emptyList())
        assertEquals("original", original.readText())
    }
}
