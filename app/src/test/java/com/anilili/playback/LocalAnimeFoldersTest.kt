package com.anilili.playback

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.media3.common.MimeTypes
import com.anilili.BuildConfig
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class LocalAnimeFoldersTest {
    @get:Rule val temporary = TemporaryFolder()
    private val authority = "fixture.local.anime"
    private val tree get() = DocumentsContract.buildTreeDocumentUri(authority, "root")
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val provider = TreeProvider()

    @Before fun setup() {
        provider.attachInfo(context, ProviderInfo().apply { authority = this@LocalAnimeFoldersTest.authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private fun scan() = runBlocking { LocalAnimeFolders.scan(context, tree) }

    @Test fun subtitleDocumentsStayInTheirOwnFolderAndUseTheirActualMimeTypes() {
        provider.rootName = "Cowboy Bebop"
        provider.children["root"] = listOf(
            Node("video", "E01.mkv"), Node("video2", "E010.mp4"), Node("other", "Other", true),
            Node("sub/?#", "e01.en.srt"), Node("two", "E01.jpn.ass"), Node("three", "E01.vtt"),
            Node("other-track", "E010.pt-BR.forced.SSA"), Node("partial", "E01.part.srt"),
            Node("empty", "E01.fr.srt", size = 0), Node("huge", "E01.es.srt", size = MAX_SUBTITLE_BYTES + 1),
        )
        provider.children["other"] = listOf(Node("wrong", "E01.en.srt"))
        val contents = temporary.newFile().apply { writeText("1\n00:00:00,000 --> 00:00:01,000\nHello\n") }
        provider.metadata["sub/?#"] = contents
        val videos = scan().folders.single().videos
        assertTrue(provider.opened.isEmpty())
        val tracks = videos.first().subtitles.associateBy { it.language }
        assertEquals(3, videos.first().subtitles.size)
        assertEquals(MimeTypes.TEXT_SSA, tracks.getValue("ja").mimeType)
        assertEquals(MimeTypes.TEXT_VTT, tracks.getValue("und").mimeType)
        val english = tracks.getValue("en")
        assertEquals(MimeTypes.APPLICATION_SUBRIP, english.mimeType)
        assertEquals(contents.readText(), context.contentResolver.openInputStream(Uri.parse(english.uri))!!
            .bufferedReader().use { it.readText() })
        assertEquals("pt-BR", videos.last().subtitles.single().language)
        assertEquals(MimeTypes.TEXT_SSA, videos.last().subtitles.single().mimeType)
    }

    @Test fun tvIndexOnlyAttachesReadableSubtitlesInTheSelectedFolder() = runBlocking<Unit> {
        shadowOf(context).grantPermissions(TvVideoFolders.permission)
        if (BuildConfig.FLAVOR != "tv") {
            assertFalse(TvVideoFolders.allowed(context))
            return@runBlocking
        }
        val source = temporary.newFile().apply { writeText("WEBVTT\n\n") }
        val media = object : TreeProvider() {
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                assertEquals("r", mode)
                if (uri.lastPathSegment == "3") throw SecurityException()
                assertEquals("2", uri.lastPathSegment)
                return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            }

            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
                val modern = Build.VERSION.SDK_INT >= 29
                val folder = if (modern) "Anime/Cowboy Bebop/" else "/storage/sdcard/Anime/Cowboy Bebop/"
                return MatrixCursor(requireNotNull(projection)).apply {
                    if (uri.lastPathSegment == "file") {
                        for ((id, name) in listOf(2 to "E01.en.vtt", 3 to "E01.es.srt", 4 to "E01.fr.vtt")) {
                            val path = if (id == 4) folder + "Other/" else folder
                            addRow(arrayOf<Any?>(id, name, 8L, if (modern) path else path + name))
                        }
                    } else if (modern) {
                        addRow(arrayOf<Any?>(1, "E01.mp4", 200L, folder, "external_primary"))
                    } else addRow(arrayOf<Any?>(1, "E01.mp4", 200L, folder + "E01.mp4"))
                }
            }
        }
        media.attachInfo(context, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", media)
        val folder = TvVideoFolders.choices(context).single { "Cowboy Bebop" in it.label }
        val selected = TvVideoFolders.scan(context, folder.uri)
        val track = selected.folders.single().videos.single().subtitles.single()
        assertEquals("en", track.language)
        assertTrue(track.uri.endsWith("/file/2"))
    }

    @Test fun desktopLayoutUsesOnlyNumericHintsAndFilenameAudio() {
        provider.children["root"] = listOf(Node("series", "Frieren", true), Node("catalog", "saved.lib"))
        provider.children["series"] = listOf(
            Node("a/#?%", "Frieren - E2 - Road [Dub].mkv", size = null),
            Node("b", "Frieren - E1 [Sub].mp4"), Node("res", "Resources", true),
            Node("partial", "Frieren - E3.part.mp4"), Node("empty", "Frieren - E4.mkv", size = 0),
        )
        provider.children["res"] = listOf(Node("info", "info.json"))
        provider.metadata["info"] = temporary.newFile().apply {
            writeText("""{"animeId":42,"title":"Frieren","fileName":"Frieren - E2 - Road [Dub].mkv","audio":"sub","episode":2}""")
        }
        provider.metadata["catalog"] = temporary.newFile().apply {
            writeText("""[{"id":99,"title":"Frieren","episodes":5}]""")
        }
        val result = scan()
        assertFalse(result.truncated)
        val group = result.folders.single()
        assertEquals(42, group.hintedId)
        assertEquals(listOf("1", "2"), group.videos.map { it.episode })
        assertEquals(listOf("sub", "dub"), group.videos.map { it.category })
        assertEquals(0L, group.videos.last().size)
        assertEquals(DocumentsContract.buildDocumentUriUsingTree(tree, "a/#?%").toString(), group.videos.last().uri)
        assertEquals(setOf("catalog", "info"), provider.opened)
    }

    @Test fun looseFilesAndNestedSeasonsHaveStableDistinctKeys() {
        provider.children["root"] = listOf(
            Node("one", "Frieren - 01.mkv"), Node("two", "Cowboy Bebop - E12.mp4"),
            Node("three", "Frieren - 02.mkv"), Node("sub", "Frieren", true), Node("root", "cycle", true),
            Node("catalog", "saved.lib"),
        )
        provider.metadata["catalog"] = temporary.newFile().apply {
            writeText("""[{"title":"Frieren","id":42},{"title":"Cowboy Bebop","id":4294967297}]""")
        }
        provider.children["sub"] = listOf(Node("s", "Season 2", true), Node("b", "Episode 4 - Title [1080p].mp4"))
        provider.children["s"] = listOf(Node("c", "S02E01.mp4"))
        val first = scan().folders
        assertEquals(4, first.size)
        assertEquals(4, first.map { it.key }.distinct().size)
        assertEquals(listOf("1", "2"), first.single { it.videos.size == 2 }.videos.map { it.episode })
        assertEquals(42, first.single { it.videos.size == 2 }.hintedId)
        assertNull(first.single { it.name == "Cowboy Bebop" }.hintedId)
        assertNull(first.single { it.name == "Frieren Season 2" }.hintedId)
        provider.children["root"] = provider.children.getValue("root").reversed()
        assertEquals(first, scan().folders)
    }

    @Test fun selectedSeriesAndPrivateCollectionsUseTheirOwnBoundaries() {
        provider.rootName = "Frieren"
        provider.children["root"] = listOf(
            Node("ep", "Episode 1.mkv"), Node("cave", "Hidden", true),
            Node("private", "Anime Collection", true), Node("bad", "Unavailable", true),
        )
        provider.children["cave"] = listOf(Node("x", "Episode 2.mp4"), Node("marker", ".anilife-collection"))
        provider.unreadable = "bad"
        val result = scan()
        assertTrue(result.truncated)
        assertEquals("Frieren", result.folders.single().name)
        assertEquals("1", result.folders.single().videos.single().episode)
        assertFalse("private" in provider.queried)
        provider.children["root"] = provider.children.getValue("cave")
        assertTrue(scan().folders.isEmpty())
        provider.unreadable = "root"
        assertTrue(runCatching { scan() }.isFailure)
    }

    @Test fun oversizedAndInvalidSidecarsDoNotBlockDetectionOrRetargetFiles() {
        provider.rootName = "Frieren"
        provider.children["root"] = listOf(Node("res", "Resources", true), Node("library", "saved.lib", size = 2_000_000L),
            Node("ep", "Episode 1.mkv"))
        provider.children["res"] = listOf(Node("info", "info.json", size = null))
        val info = temporary.newFile()
        provider.metadata["info"] = info
        listOf("""{"animeId":43,"title":"Frieren","fileName":"Episode 1.mkv"}""" + " ".repeat(65_536),
            """{"animeId":42,"title":"Other","fileName":"../../other.mkv"}""", "{").forEach {
            info.writeText(it)
            val folder = scan().folders.single()
            assertNull(folder.hintedId)
            assertEquals("1", folder.videos.single().episode)
            assertEquals(setOf("info"), provider.opened)
        }
    }

    @Test fun deepTreeReportsIncompleteScanAndStopsDescending() {
        var parent = "root"
        repeat(24) {
            val next = "dir-$it"
            provider.children[parent] = listOf(Node(next, "Nested", true))
            parent = next
        }
        assertTrue(scan().truncated)
        assertFalse(parent in provider.queried)
    }

    @Test fun pickedTreeToPlayableOfflineEpisodeUsesOnlyReadAccess() = runBlocking<Unit> {
        val video = temporary.newFile().apply { writeBytes(byteArrayOf(1, 4, 9, 16)) }
        provider.children["root"] = listOf(Node("opaque", "Cowboy Bebop - E07 [Dub].mkv"))
        provider.metadata["opaque"] = video
        val scan = LocalAnimeFolders.scan(context, tree)
        val result = matchLocalAnime(scan, LocalAnimeIndex(tree.toString()),
            lookup = { error("No desktop hint") },
            search = { query ->
                assertEquals("Cowboy Bebop", query)
                listOf(LocalAnimeCandidate(1, query, null, episodes = 26))
            }, progress = { _, _ -> })
        assertTrue(provider.opened.isEmpty())
        val links = result.index.videos.map { it.asOfflineFile() }
        val id = playableOfflineEpisodeId(1, "dub", "7", emptyList(), links)
        val episode = offlineEpisodes(emptyList(), links).single { it.id == id }
        val uri = Uri.parse(requireNotNull(episode.exported).uri)
        assertEquals("opaque", DocumentsContract.getDocumentId(uri))
        context.contentResolver.openAssetFileDescriptor(uri, "r")!!.use { asset ->
            asset.createInputStream().use { assertArrayEquals(video.readBytes(), it.readBytes()) }
        }
        assertTrue(result.index.without(setOf(episode.id)).videos.isEmpty())
        assertTrue(video.isFile)
    }

    @Test fun tvFolderBrowserUsesSeasonAndAudioWhenNamesAreBare() {
        assertEquals("Cowboy Bebop" to "dub", TvVideoFolders.describe("Anime/Cowboy Bebop/Dub", "E03.mkv"))
        assertEquals("Frieren Season 2" to "sub", TvVideoFolders.describe("Anime/Frieren/Season 2", "01 [Sub].mp4"))
        assertEquals("Frieren" to "dub", TvVideoFolders.describe("Anime", "Frieren - E2 [Dub].mkv"))
        assertEquals("Frieren Season 2" to "sub", TvVideoFolders.describe("Anime/Frieren", "S02E01.mkv"))
    }

    @Test fun cancelledScanCannotStartAnotherFolderQuery() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        provider.children["root"] = listOf(Node("child", "Frieren", true))
        provider.onRoot = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { LocalAnimeFolders.scan(context, tree) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
        } finally {
            release.countDown()
        }
        job.join()
        assertFalse("child" in provider.queried)
    }

    private data class Node(val id: String, val name: String, val directory: Boolean = false, val size: Long? = 100L)

    private open class TreeProvider : ContentProvider() {
        val children = mutableMapOf<String, List<Node>>()
        val metadata = mutableMapOf<String, File>()
        val opened = mutableSetOf<String>()
        val queried = mutableSetOf<String>()
        var rootName = "Downloads"
        var unreadable: String? = null
        var onRoot: () -> Unit = {}
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("Unexpected write")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = error("Unexpected write")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Unexpected write")
        override fun getType(uri: Uri) = "application/json"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            assertEquals("r", mode)
            val id = DocumentsContract.getDocumentId(uri)
            opened += id
            return ParcelFileDescriptor.open(metadata.getValue(id), ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
            sortOrder: String?): Cursor {
            assertEquals("root", DocumentsContract.getTreeDocumentId(uri))
            val id = DocumentsContract.getDocumentId(uri)
            if (id == unreadable) throw SecurityException()
            queried += id
            val entries = if (uri.lastPathSegment == "children") {
                if (id == "root") onRoot()
                children[id].orEmpty()
            } else listOf(Node(id, rootName, true))
            val columns = requireNotNull(projection)
            return MatrixCursor(columns).apply {
                entries.forEach { row ->
                    addRow(columns.map {
                        when (it) {
                            Document.COLUMN_DOCUMENT_ID -> row.id
                            Document.COLUMN_DISPLAY_NAME -> row.name
                            Document.COLUMN_MIME_TYPE -> if (row.directory) Document.MIME_TYPE_DIR else "application/octet-stream"
                            Document.COLUMN_SIZE -> row.size
                            else -> 0
                        }
                    }.toTypedArray<Any?>())
                }
            }
        }
    }
}
