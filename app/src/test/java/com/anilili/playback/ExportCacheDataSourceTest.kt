package com.anilili.playback

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ExportCacheDataSourceTest {
    @Test
    fun `failed opens close before the fence drains and preserve the original failure`() = runBlocking {
        val pipeline = EpisodeSavePipeline()
        val closeStarted = CountDownLatch(1)
        val finishClose = CountDownLatch(1)
        val closed = AtomicBoolean()
        val prepared = CountDownLatch(1)
        val paused = CompletableDeferred<Unit>()
        val primary = IOException("open failed")
        val cleanup = IOException("close failed")
        val upstream = object : DataSource {
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long = throw primary
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun getUri(): Uri? = null
            override fun close() {
                closeStarted.countDown()
                check(finishClose.await(5, TimeUnit.SECONDS))
                closed.set(true)
                throw cleanup
            }
        }
        val source = pipeline.source(upstream)
        val reader = async(Dispatchers.IO) {
            runCatching { source.open(DataSpec(Uri.parse("https://media.invalid/fail"))) }.exceptionOrNull()
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { closeStarted.await(5, TimeUnit.SECONDS) })
            val writer = async {
                pipeline.save(MutableStateFlow(false), { paused.complete(Unit) }, {},
                    { assertTrue(closed.get()); prepared.countDown() }, { true }) { Unit }
            }
            withTimeout(5_000) { paused.await() }
            assertFalse(withContext(Dispatchers.IO) { prepared.await(100, TimeUnit.MILLISECONDS) })
            finishClose.countDown()
            val error = withTimeout(5_000) { reader.await() }
            assertSame(primary, error)
            assertTrue(primary.suppressed.contains(cleanup))
            withTimeout(5_000) { writer.await() }
            runCatching { source.close() }
            pipeline.save(MutableStateFlow(false), {}, {}, {}, { true }) { Unit }
        } finally {
            finishClose.countDown()
        }
    }

    @Test
    fun `cached bytes remain readable with the export network fence held`() = runBlocking {
        val app: Context = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "export-cache-").toFile()
        val database = StandaloneDatabaseProvider(app)
        val cache = SimpleCache(root, NoOpCacheEvictor(), database)
        try {
            val data = byteArrayOf(1, 2, 3, 4)
            val hole = cache.startReadWrite("episode", 0, data.size.toLong())
            try {
                val file = cache.startFile("episode", 0, data.size.toLong())
                file.writeBytes(data)
                cache.commitFile(file, data.size.toLong())
            } finally {
                cache.releaseHoleSpan(hole)
            }
            EpisodeSavePipeline().save(MutableStateFlow(false), {}, {}, prepare = {
                val source = cacheOnlyExportSourceFactory(cache).createDataSource()
                try {
                    source.open(DataSpec.Builder().setUri(Uri.parse("https://media.invalid/episode"))
                        .setKey("episode").setLength(data.size.toLong()).build())
                    val read = ByteArray(data.size)
                    var offset = 0
                    while (offset < read.size) {
                        val count = source.read(read, offset, read.size - offset)
                        check(count > 0)
                        offset += count
                    }
                    assertArrayEquals(data, read)
                } finally {
                    source.close()
                }
            }, allowOverlap = { false }) { Unit }
        } finally {
            cache.release()
            database.close()
            check(root.canonicalFile.toPath().startsWith(app.cacheDir.canonicalFile.toPath()))
            root.deleteRecursively()
        }
    }

    @Test
    fun `missing cached bytes fail without any network transport`() {
        val app: Context = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "export-cache-miss-").toFile()
        val database = StandaloneDatabaseProvider(app)
        val cache = SimpleCache(root, NoOpCacheEvictor(), database)
        try {
            val source = cacheOnlyExportSourceFactory(cache).createDataSource()
            val error = try {
                runCatching {
                    source.open(DataSpec.Builder().setUri(Uri.parse("https://media.invalid/missing"))
                        .setLength(4).build())
                }.exceptionOrNull()
            } finally {
                source.close()
            }
            assertTrue(error is IOException)
        } finally {
            cache.release()
            database.close()
            check(root.canonicalFile.toPath().startsWith(app.cacheDir.canonicalFile.toPath()))
            root.deleteRecursively()
        }
    }
}
