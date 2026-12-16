package com.anilili.playback

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ExportRecordCommitTest {
    private fun record() = ExportedEpisode(
        downloadId = UUID.randomUUID().toString(),
        uri = "content://test/finished",
        fileName = "episode.mp4",
        metadata = EpisodeDownloadMetadata(1, "Test series", "1", provider = "test", category = "sub"),
    )

    @Test
    fun `cold start restores committed records once before workers inspect them`() {
        val app: Context = RuntimeEnvironment.getApplication()
        val disk = app.getSharedPreferences("restore-export-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = disk
        }
        val file = File.createTempFile("saved-episode-", ".mp4", app.cacheDir)
        try {
            val saved = record().copy(uri = file.toURI().toASCIIString())
            disk.edit().putString("records", Json.encodeToString(listOf(saved)))
                .putStringSet("pending", setOf(saved.downloadId)).commit()
            EpisodeExport.restoreExported(context)
            assertEquals(listOf(saved), EpisodeExport.exported.value)
            assertTrue(EpisodeExport.isPending(context, saved.downloadId))
            val next = record()
            EpisodeExport.rememberExported(context, next)
            EpisodeExport.defer(next.downloadId)
            EpisodeExport.restoreExported(context)
            assertEquals(setOf(saved.downloadId, next.downloadId), EpisodeExport.exported.value.map { it.downloadId }.toSet())
            assertEquals(EpisodeExportState.PENDING, EpisodeExport.statuses.value[next.downloadId]?.state)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `failed durable record write leaves the saved-library flow and disk unchanged`() {
        val app: Context = RuntimeEnvironment.getApplication()
        val disk = app.getSharedPreferences("failed-export-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val failing = object : SharedPreferences by disk {
            override fun edit(): SharedPreferences.Editor {
                val delegate = disk.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        delegate.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean = false
                }
            }
        }
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = failing
        }
        val before = EpisodeExport.exported.value
        val error = runCatching { EpisodeExport.rememberExported(context, record()) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(before, EpisodeExport.exported.value)
        assertTrue(disk.all.isEmpty())
    }

    @Test
    fun `saved-library emission follows a committed record that survives readback`() {
        val app: Context = RuntimeEnvironment.getApplication()
        val disk = app.getSharedPreferences("committed-export-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = disk
        }
        val record = record()
        EpisodeExport.rememberExported(context, record)
        assertTrue(EpisodeExport.exported.value.any { it.downloadId == record.downloadId })
        assertTrue(disk.all.values.filterIsInstance<String>().any { it.contains(record.downloadId) })
    }

    @Test
    fun `concurrent record commits retain both saved episodes`() {
        val app: Context = RuntimeEnvironment.getApplication()
        val disk = app.getSharedPreferences("concurrent-export-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val first = record()
        val second = record()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondAttempted = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val stopOnce = AtomicBoolean(true)
        val delayed = object : SharedPreferences by disk {
            override fun edit(): SharedPreferences.Editor {
                val delegate = disk.edit()
                var raw = ""
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        raw = value.orEmpty()
                        delegate.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean {
                        if (raw.contains(first.downloadId) && stopOnce.compareAndSet(true, false)) {
                            blocked.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        return delegate.commit()
                    }
                }
            }
        }
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = delayed
        }
        val threads = Executors.newFixedThreadPool(2)
        try {
            val a = threads.submit { EpisodeExport.rememberExported(context, first) }
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            val b = threads.submit {
                secondAttempted.countDown()
                EpisodeExport.rememberExported(context, second)
                secondDone.countDown()
            }
            assertTrue(secondAttempted.await(5, TimeUnit.SECONDS))
            assertFalse(secondDone.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            a.get(5, TimeUnit.SECONDS)
            b.get(5, TimeUnit.SECONDS)
            val ids = EpisodeExport.exported.value.map { it.downloadId }.toSet()
            assertTrue(first.downloadId in ids && second.downloadId in ids)
            val raw = disk.all.values.filterIsInstance<String>().joinToString()
            assertTrue(raw.contains(first.downloadId) && raw.contains(second.downloadId))
        } finally {
            release.countDown()
            threads.shutdownNow()
        }
    }
}
