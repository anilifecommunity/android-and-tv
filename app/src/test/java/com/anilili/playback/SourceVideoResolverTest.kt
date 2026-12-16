package com.anilili.playback

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceVideoResolverTest {
    private val owner = "a".repeat(64)
    private val installation = InstalledExtensionSource(owner, "https://source.example/", "quickjs:fixture", "Fixture", "1", 1, "b".repeat(64), 1, true, null)
    private val authority = SourceResourceAuthority(installation, "profile", "c".repeat(64), "d".repeat(64))
    private val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
    private val ref = MediaRef(MediaKind.TV, source.mediaKey(MediaKind.TV), emptyList(), sourceRef = source)
    private val unit = SourceMediaUnit("profile", "d".repeat(64), ref, "one", "private-one", "Episode", "1", 1, null, null, null, null, null, null)
    private fun stream(quality: String, subtitles: List<SourceVideoSubtitle> = emptyList()) = SourceVideoSource("https://video.example/$quality.mp4", quality, null,
        SourceVideoContainer.MP4, Headers.headersOf(), SourceVideoAudio.SUB, null, subtitles, null, null)
    private fun result(vararg sources: SourceVideoSource) = SourceVideoResult(sources.toList(), authority)

    @Test fun firstPlayableReturnsWhileLaterQualityAndCaptionsRetainStableIndexes() = runTest {
        val resolver = SourceVideoResolver(backgroundScope, { "profile" to 1L }) { it.sources.isNotEmpty() }
        val finish = CompletableDeferred<Unit>()
        val low = stream("720p")
        val captions = listOf(SourceVideoSubtitle("https://captions.example/en.vtt", "en", null, null, "vtt", true))
        val first = async { resolver.resolve(owner, "route", unit, "profile" to 1L) { update ->
            update(result(low)); delay(1000)
            update(result(stream("720p", captions), stream("1080p", captions)))
            finish.await()
        } }
        runCurrent()
        val available = first.await()
        assertEquals(listOf("720p"), available.sources.map { it.quality })
        assertEquals(SourceResolutionStatus.RESOLVING, available.resolutionStatus.value)
        advanceTimeBy(1000); runCurrent()
        assertEquals(listOf("720p", "1080p"), available.sources.map { it.quality })
        assertEquals(low.url, available.sources[0].url)
        assertEquals(1, available.sources[0].subtitles.size)
        finish.complete(Unit); runCurrent()
        assertEquals(SourceResolutionStatus.COMPLETE, available.resolutionStatus.value)
    }

    @Test fun partialFailureAndDeadlineRetainAlreadyReturnedPlayableResults() = runTest {
        val resolver = SourceVideoResolver(backgroundScope, { "profile" to 1L }) { it.sources.isNotEmpty() }
        val fail = CompletableDeferred<Unit>()
        val first = async { resolver.resolve(owner, "route", unit, "profile" to 1L) { update ->
            update(result(stream("720p"))); fail.await(); error("private provider diagnostic")
        } }
        runCurrent(); val partial = first.await()
        fail.complete(Unit); runCurrent()
        assertEquals(SourceResolutionStatus.PARTIAL_FAILURE, partial.resolutionStatus.value)
        assertEquals("720p", partial.sources.single().quality)
        val second = async { resolver.resolve(owner, "route", unit, "profile" to 1L) { update ->
            update(result(stream("1080p"))); awaitCancellation()
        } }
        runCurrent(); val timed = second.await()
        advanceTimeBy(60_001); runCurrent()
        assertEquals(SourceResolutionStatus.PARTIAL_FAILURE, timed.resolutionStatus.value)
        assertEquals("1080p", timed.sources.single().quality)
    }

    @Test fun routeAndProfileRetirementCancelProducerAndRejectLateCallbacks() = runTest {
        var stamp = "profile" to 1L
        val resolver = SourceVideoResolver(backgroundScope, { stamp }) { it.sources.isNotEmpty() }
        var update: (suspend (SourceVideoResult) -> Unit)? = null
        var drained = 0
        suspend fun start(): SourceVideoResult {
            val first = async { resolver.resolve(owner, "route", unit, stamp) { emit ->
                try { update = emit; emit(result(stream("720p"))); awaitCancellation() }
                finally { drained++ }
            } }
            runCurrent(); return first.await()
        }
        val first = start()
        resolver.cancel(owner, "other-route"); runCurrent()
        assertEquals(0, drained)
        resolver.cancel(owner, "route"); runCurrent()
        assertEquals(1, drained)
        assertEquals(SourceResolutionStatus.CANCELLED, first.resolutionStatus.value)
        assertTrue(runCatching { update!!.invoke(result(stream("720p"), stream("1080p"))) }.isFailure)
        assertEquals(1, first.sources.size)
        val second = start()
        stamp = "another-profile" to 2L
        advanceTimeBy(251); runCurrent()
        assertEquals(2, drained)
        assertEquals(SourceResolutionStatus.CANCELLED, second.resolutionStatus.value)
    }

    @Test fun changedVariantOrAuthorityCannotRepointAnExistingSelection() {
        val initial = result(stream("720p"))
        assertTrue(runCatching { initial.update(result(stream("1080p"))) }.isFailure)
        val foreign = SourceVideoResult(listOf(stream("720p")), SourceResourceAuthority(installation, "profile", "e".repeat(64), "d".repeat(64)))
        assertTrue(runCatching { initial.update(foreign) }.isFailure)
        assertEquals("720p", initial.sources.single().quality)
    }
}
