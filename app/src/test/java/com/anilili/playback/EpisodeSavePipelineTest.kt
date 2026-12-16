package com.anilili.playback

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeSavePipelineTest {
    @Test
    fun `first episode publishes while the next download is still running`() = runBlocking {
        val pipeline = EpisodeSavePipeline()
        val firstStarted = CountDownLatch(1)
        val stopFirst = CountDownLatch(1)
        val firstStopped = AtomicBoolean(false)
        val resumed = CountDownLatch(1)
        val nextStarted = CountDownLatch(1)
        val finishNext = CountDownLatch(1)
        val queue = async(Dispatchers.IO) {
            pipeline.download {
                firstStarted.countDown()
                check(stopFirst.await(5, TimeUnit.SECONDS))
                firstStopped.set(true)
            }
            check(resumed.await(5, TimeUnit.SECONDS))
            pipeline.download {
                nextStarted.countDown()
                check(finishNext.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { firstStarted.await(5, TimeUnit.SECONDS) })
            val saved = pipeline.save(
                playing = MutableStateFlow(false),
                pauseDownloads = { stopFirst.countDown() },
                resumeDownloads = { resumed.countDown() },
                prepare = { assertTrue(firstStopped.get()) },
                allowOverlap = { true },
                publish = {
                    assertTrue(withContext(Dispatchers.IO) { nextStarted.await(5, TimeUnit.SECONDS) })
                    assertFalse(queue.isCompleted)
                    "episode-1.mp4"
                },
            )
            assertEquals("episode-1.mp4", saved)
            assertFalse(queue.isCompleted)
        } finally {
            stopFirst.countDown()
            resumed.countDown()
            finishNext.countDown()
            queue.await()
        }
    }

    @Test
    fun `unexpected resumed network cannot enter heavy preparation or serialized publication`() = runBlocking {
        val pipeline = EpisodeSavePipeline()
        val attempted = CountDownLatch(1)
        val entered = CountDownLatch(1)
        var network: kotlinx.coroutines.Deferred<Unit>? = null
        pipeline.save(
            playing = MutableStateFlow(false),
            pauseDownloads = {},
            resumeDownloads = {},
            prepare = {
                network = async(Dispatchers.IO) {
                    attempted.countDown()
                    pipeline.download { entered.countDown() }
                }
                assertTrue(withContext(Dispatchers.IO) { attempted.await(5, TimeUnit.SECONDS) })
                assertFalse(withContext(Dispatchers.IO) { entered.await(100, TimeUnit.MILLISECONDS) })
            },
            allowOverlap = { false },
            publish = {
                assertFalse(withContext(Dispatchers.IO) { entered.await(100, TimeUnit.MILLISECONDS) })
            },
        )
        withTimeout(5_000) { network!!.await() }
        assertEquals(0L, entered.count)
    }

    @Test
    fun `playback cancels heavy preparation before restoring downloads without publishing`() = runBlocking {
        val pipeline = EpisodeSavePipeline()
        val playing = MutableStateFlow(false)
        val began = CompletableDeferred<Unit>()
        val cleaned = AtomicBoolean(false)
        val resumed = AtomicInteger()
        val published = AtomicBoolean(false)
        val export = async {
            runCatching {
                pipeline.save(
                    playing,
                    pauseDownloads = {},
                    resumeDownloads = { assertTrue(cleaned.get()); resumed.incrementAndGet() },
                    prepare = {
                        try {
                            began.complete(Unit)
                            awaitCancellation()
                        } finally {
                            cleaned.set(true)
                        }
                    },
                    allowOverlap = { true },
                    publish = { published.set(true) },
                )
            }
        }
        withTimeout(5_000) { began.await() }
        playing.value = true
        val error = withTimeout(5_000) { export.await() }.exceptionOrNull()
        assertTrue(error is ExportDeferredForPlayback)
        assertEquals(1, resumed.get())
        assertFalse(published.get())
        playing.value = false
        pipeline.save(playing, {}, {}, {}, { true }) { pipeline.download { Unit } }
    }

    @Test
    fun `playback can interrupt download task draining before preparation begins`() = runBlocking {
        val pipeline = EpisodeSavePipeline()
        val playing = MutableStateFlow(false)
        val pausing = CompletableDeferred<Unit>()
        val resumed = AtomicInteger()
        val attempt = async {
            runCatching {
                pipeline.save(playing, {
                    pausing.complete(Unit)
                    awaitCancellation()
                }, { resumed.incrementAndGet() },
                    { error("Must not prepare before download tasks drain") }, { true }) { error("Must not publish") }
            }
        }
        withTimeout(5_000) { pausing.await() }
        playing.value = true
        val error = withTimeout(5_000) { attempt.await() }.exceptionOrNull()
        assertTrue(error is ExportDeferredForPlayback)
        assertEquals(1, resumed.get())
    }

    @Test
    fun `already playing leaves download state untouched`() = runBlocking {
        val touches = AtomicInteger()
        val error = runCatching {
            EpisodeSavePipeline().save(
                MutableStateFlow(true),
                { touches.incrementAndGet() },
                { touches.incrementAndGet() },
                { touches.incrementAndGet() },
                { true },
            ) { touches.incrementAndGet() }
        }.exceptionOrNull()
        assertTrue(error is ExportDeferredForPlayback)
        assertEquals(0, touches.get())
    }

    @Test
    fun `cancelled writer waiting for network does not leak permits or leave a pause`() = runBlocking {
        val pipeline = EpisodeSavePipeline()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reader = async(Dispatchers.IO) {
            pipeline.download {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val paused = CompletableDeferred<Unit>()
        val resumed = AtomicInteger()
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val export = launch {
                pipeline.save(MutableStateFlow(false), { paused.complete(Unit) }, { resumed.incrementAndGet() },
                    { error("cancelled preparation must not run") }, { true }) { error("must not publish") }
            }
            withTimeout(5_000) { paused.await(); export.cancelAndJoin() }
            assertEquals(1, resumed.get())
        } finally {
            release.countDown()
            reader.await()
        }
        pipeline.save(MutableStateFlow(false), {}, {}, {}, { true }) { pipeline.download { Unit } }
    }

    @Test
    fun `preparation and publication failures restore transfers and resume exactly once`() = runBlocking {
        for (failPreparation in listOf(true, false)) {
            val pipeline = EpisodeSavePipeline()
            val resumed = AtomicInteger()
            val published = AtomicBoolean()
            val error = runCatching {
                pipeline.save(
                    MutableStateFlow(false), {}, { resumed.incrementAndGet() },
                    { if (failPreparation) throw IOException("failed preparation") },
                    { true },
                ) { published.set(true); throw IOException("destination full") }
            }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(!failPreparation, published.get())
            assertEquals(1, resumed.get())
            pipeline.download { Unit }
        }
    }

    @Test
    fun `a transfer that cannot drain yields without publishing or retaining the pause`() = runBlocking {
        val pipeline = EpisodeSavePipeline(drainTimeoutMillis = 100)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resumed = AtomicInteger()
        val prepared = AtomicBoolean()
        val reader = async(Dispatchers.IO) {
            pipeline.download {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val error = runCatching {
                pipeline.save(MutableStateFlow(false), {}, { resumed.incrementAndGet() },
                    { prepared.set(true) }, { true }) { error("Must not publish") }
            }.exceptionOrNull()
            assertTrue(error is ExportDeferredForTransfers)
            assertFalse(prepared.get())
            assertEquals(1, resumed.get())
        } finally {
            release.countDown()
            reader.await()
        }
        pipeline.save(MutableStateFlow(false), {}, {}, {}, { true }) { Unit }
    }

    @Test
    fun `pressure and unknown capacity retain the serialized path and byte arithmetic cannot wrap`() {
        fun allowed(conservative: Boolean = false, low: Boolean = false, playing: Boolean = false,
                    bytes: Long = 100, free: Long = Long.MAX_VALUE, target: Long? = Long.MAX_VALUE) =
            mayOverlapExportPublication(conservative, low, playing, bytes, free, target)
        assertTrue(allowed())
        assertFalse(allowed(conservative = true))
        assertFalse(allowed(low = true))
        assertFalse(allowed(playing = true))
        assertFalse(allowed(bytes = 0))
        assertFalse(allowed(free = DownloadStorage.HEADROOM_BYTES))
        assertFalse(allowed(target = null))
        assertFalse(allowed(target = 0))
        assertEquals(Long.MAX_VALUE, exportSpaceNeeded(Long.MAX_VALUE, 2))
        assertEquals(DownloadStorage.HEADROOM_BYTES, exportSpaceNeeded(-1, 2))
    }
}
