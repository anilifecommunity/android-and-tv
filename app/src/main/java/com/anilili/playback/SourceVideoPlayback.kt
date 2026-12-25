package com.anilili.playback

import com.anilili.data.extensions.SourceMediaDetail
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.SourceVideoResult
import com.anilili.data.extensions.SourceCatalogRepository
import com.anilili.data.model.SubtitleItem
import com.anilili.data.reading.ReadingProgressWriter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class SourceVideoResume(val video: SourceVideoState, val detail: SourceMediaDetail?, val units: List<SourceMediaUnit>)

/** One process-owned source session; a screen never owns its transport or final progress write. */
internal class SourceVideoPlayback(private val scope: CoroutineScope,
    private val stamp: () -> Pair<String?, Long>, private val verify: suspend (SourceVideoState) -> Unit,
    private val save: suspend (SourceVideoState, Long, Long, Boolean) -> Unit,
    private val incognito: () -> Boolean,
    private val clock: (String) -> Triple<String, Long, Long>? = PlaybackService::sourcePosition,
    private val dispose: (SourceVideoState) -> Unit = SourceVideoState::close,
    playable: (SourceVideoResult) -> Boolean = { it.sources.isNotEmpty() },
    private val preferred: ((SourceVideoState) -> Int?)? = null,
    private val prepareVariant: (suspend (SourceVideoState, Int) -> SourceVideoMedia)? = null,
    private val captions: (suspend (SourceVideoState) -> List<SubtitleItem>)? = null,
    private val playIntent: (String) -> Boolean? = PlaybackService::sourcePlayIntent,
    private val pause: (String) -> Unit = PlaybackService::pauseSourcePlayback) {
    private val resolver = SourceVideoResolver(scope, stamp, playable)
    private val _state = MutableStateFlow<SourceVideoResume?>(null)
    val state = _state.asStateFlow()
    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()
    private class Mark(val video: SourceVideoState, val position: Long, val duration: Long, val privateSession: Boolean)
    private var lastMark: Mark? = null
    private val automaticAttempts = mutableSetOf<Int>()
    private var automaticDestination: SourceVideoResult? = null
    private var pendingPicture: SourceVideoResult? = null

    fun arrivedAutomatically(video: SourceVideoState) = automaticDestination === video.result

    fun pictureReady(video: SourceVideoState) {
        if (_state.value?.video === video && pendingPicture === video.result) pendingPicture = null
    }
    private val writer = ReadingProgressWriter<Mark>(scope, accept = { it.video.stamp == stamp() }, save = {
        save(it.video, it.position, it.duration, it.privateSession)
        _saveFailed.value = false
    }, failed = { _saveFailed.value = true })

    init { scope.launch {
        state.collectLatest { resume ->
            val video = resume?.video ?: return@collectLatest
            while (isActive) {
                try { requireCurrent(video) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { release(video); return@collectLatest }
                if (_state.value?.video === video) capture()
                if (_state.value?.video === video) refreshAvailability(video)
                delay(1_000)
            }
        }
    } }

    private suspend fun requireCurrent(video: SourceVideoState) {
        check(video.stamp == stamp())
        verify(video)
        check(video.stamp == stamp())
    }

    suspend fun resolve(catalogue: SourceCatalogRepository, owner: String, route: String, unit: SourceMediaUnit,
        category: String, expectedStamp: Pair<String?, Long>): SourceVideoResult =
        resolver.resolve(owner, route, unit, expectedStamp) { update -> catalogue.observeStreams(owner, route, unit, category, update) }

    fun cancelResolution(owner: String, route: String) = resolver.cancel(owner, route)

    private suspend fun refreshAvailability(video: SourceVideoState) {
        if (_state.value?.video !== video) return
        val source = video.result.sources[video.selected]
        if (source.subtitles.size > video.media.sourceSubtitleCount && captions != null) {
            try {
                val items = captions.invoke(video)
                requireCurrent(video)
                if (_state.value?.video === video) video.media.updateSubtitles(items, source.subtitles.size)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Keep the current playable captions while another source is available. */ }
        }
        if (video.manualSource || preferred == null || prepareVariant == null) return
        val index = preferred.invoke(video)?.takeIf { it != video.selected } ?: return
        if (!automaticAttempts.add(index)) return
        var prepared: SourceVideoMedia? = null
        try {
            val media = prepareVariant.invoke(video, index).also { prepared = it }
            requireCurrent(video)
            if (video.manualSource) return
            val resume = _state.value?.takeIf { it.video === video } ?: return
            val position = capture() ?: video.startMs
            val next = video.variant(index, media, position, manual = false, playWhenReady = playIntent(video.media.session.key))
            adopt(next, resume.detail, resume.units)
            prepared = null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* A late variant failure must not dispose the current playable media. */ }
        finally { prepared?.close() }
    }

    suspend fun restore(owner: String): SourceVideoResume? {
        val resume = _state.value?.takeIf { it.video.result.authority.installation.ownerKey == owner } ?: return null
        try { requireCurrent(resume.video) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { release(resume.video); return null }
        return resume.takeIf { _state.value === it }
    }

    fun adopt(video: SourceVideoState, detail: SourceMediaDetail?, units: List<SourceMediaUnit>,
        recovery: Boolean = false, automatic: Boolean = false) {
        val changingResult = _state.value?.video?.result !== video.result
        if (changingResult) automaticAttempts.clear()
        _state.value?.video?.takeUnless { it === video }?.let {
            releaseOwned(it, true, cancelResolver = it.result !== video.result || it.unit.ref != video.unit.ref || it.stamp != video.stamp)
        }
        if (changingResult) {
            pendingPicture = video.result.takeIf { recovery }
            automaticDestination = video.result.takeIf { automatic }
        }
        lastMark = null
        _state.value = SourceVideoResume(video, detail, units)
    }

    fun position(video: SourceVideoState, url: String, position: Long, duration: Long, final: Boolean = false) {
        if (_state.value?.video !== video || video.stamp != stamp() || url != video.media.stream.url || position < 0 || duration < 0) return
        // Do not replace the destination's saved position just because a failed player was prepared.
        if (pendingPicture === video.result) return
        val hidden = video.privateSession || incognito()
        val previous = lastMark
        if (previous == null || previous.video !== video || previous.position != position || previous.duration != duration || previous.privateSession != hidden) {
            val mark = Mark(video, position, duration, hidden)
            lastMark = mark
            writer.position(mark)
        }
        if (final) writer.flush()
    }

    fun capture(): Long? {
        val video = _state.value?.video ?: return null
        val value = clock(video.media.session.key) ?: return null
        position(video, value.first, value.second, value.third)
        return value.second
    }

    fun flush(): Deferred<Unit>? = writer.flush()
    fun discardPending() { writer.discardPending(); _saveFailed.value = false }

    /** Main-thread settings handoff: keep the exact item paused until its final save succeeds. */
    suspend fun quiesceForSettings() {
        val video = _state.value?.video
        if (video != null) { pause(video.media.session.key); capture() }
        flush()?.await()
        check(!_saveFailed.value) { "Save playback progress before opening source settings" }
        check(_state.value?.video === video) { "Playback changed while opening source settings" }
        if (video != null) release(video, savePosition = false)
    }

    fun release(video: SourceVideoState, savePosition: Boolean = true) {
        releaseOwned(video, savePosition, true)
    }
    private fun releaseOwned(video: SourceVideoState, savePosition: Boolean, cancelResolver: Boolean) {
        if (_state.value?.video !== video) return
        if (cancelResolver) resolver.cancelResult(video.result)
        if (savePosition) { capture(); writer.flush() }
        if (cancelResolver) {
            automaticAttempts.clear()
            automaticDestination = null
            pendingPicture = null
        }
        _state.value = null
        lastMark = null
        dispose(video)
    }

    fun releaseOtherThan(key: String?) {
        _state.value?.video?.takeIf { it.media.session.key != key }?.let { release(it) }
    }
}
