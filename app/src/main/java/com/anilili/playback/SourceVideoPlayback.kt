package com.anilili.playback

import com.anilili.data.extensions.SourceMediaDetail
import com.anilili.data.extensions.SourceMediaUnit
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
    private val dispose: (SourceVideoState) -> Unit = SourceVideoState::close) {
    private val _state = MutableStateFlow<SourceVideoResume?>(null)
    val state = _state.asStateFlow()
    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()
    private class Mark(val video: SourceVideoState, val position: Long, val duration: Long, val privateSession: Boolean)
    private var lastMark: Mark? = null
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
                delay(1_000)
            }
        }
    } }

    private suspend fun requireCurrent(video: SourceVideoState) {
        check(video.stamp == stamp())
        verify(video)
        check(video.stamp == stamp())
    }

    suspend fun restore(owner: String): SourceVideoResume? {
        val resume = _state.value?.takeIf { it.video.result.authority.installation.ownerKey == owner } ?: return null
        try { requireCurrent(resume.video) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { release(resume.video); return null }
        return resume.takeIf { _state.value === it }
    }

    fun adopt(video: SourceVideoState, detail: SourceMediaDetail?, units: List<SourceMediaUnit>) {
        _state.value?.video?.takeUnless { it === video }?.let { release(it) }
        lastMark = null
        _state.value = SourceVideoResume(video, detail, units)
    }

    fun position(video: SourceVideoState, url: String, position: Long, duration: Long, final: Boolean = false) {
        if (_state.value?.video !== video || video.stamp != stamp() || url != video.media.stream.url || position < 0 || duration < 0) return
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

    fun release(video: SourceVideoState, savePosition: Boolean = true) {
        if (_state.value?.video !== video) return
        if (savePosition) { capture(); writer.flush() }
        _state.value = null
        lastMark = null
        dispose(video)
    }

    fun releaseOtherThan(key: String?) {
        _state.value?.video?.takeIf { it.media.session.key != key }?.let { release(it) }
    }
}
