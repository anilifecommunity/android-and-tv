package com.anilili.playback

import android.app.Application
import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
class DownloadLocationPublicationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: PublicationProvider
    private lateinit var source: File
    private lateinit var existing: File
    private lateinit var target: File
    @Before fun start() {
        source = temporary.newFile("source.epub").apply { writeText("complete book") }
        existing = temporary.newFile("existing.epub").apply { writeText("keep") }
        target = File(temporary.root, "published.epub")
        provider = PublicationProvider(target)
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = MediaStore.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
    }
    private fun publish() = DownloadLocationFiles.publish(context, source, DownloadLocation.PrimaryDownloads, "Book", "Book.epub", "application/epub+zip")

    @Test fun successfulPublicationClearsPendingOnlyAfterTheCopyCompletes() {
        val result = publish()
        assertEquals(provider.uri, result.uri); assertEquals("Book.epub", result.fileName)
        assertTrue(provider.completed); assertFalse(provider.deleted)
        assertEquals(source.readText(), target.readText()); assertEquals("keep", existing.readText())
    }

    @Test fun rejectedFinalizationAndProviderExceptionsRollBackOnlyTheNewDestination() {
        for (throws in listOf(false, true)) {
            provider.reject = true; provider.throws = throws; provider.deleted = false
            try { publish(); fail("Failed publication reported success") } catch (_: IllegalStateException) { }
            assertTrue(provider.deleted); assertFalse(target.exists())
            assertEquals("complete book", source.readText()); assertEquals("keep", existing.readText())
        }
    }

    class PublicationProvider(private val file: File) : ContentProvider() {
        val uri: Uri = Uri.parse("content://media/external/downloads/42")
        var reject = false; var throws = false; var deleted = false; var completed = false
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            assertEquals(1, values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING)); completed = false
            return this.uri
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE)
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            assertEquals("complete book", file.readText()); assertEquals(0, values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
            if (throws) error("fixture publication failed")
            completed = !reject; return if (reject) 0 else 1
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int { deleted = true; file.delete(); return 1 }
        override fun getType(uri: Uri) = "application/epub+zip"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)).apply { addRow(arrayOf("Book.epub")) }
    }
}
