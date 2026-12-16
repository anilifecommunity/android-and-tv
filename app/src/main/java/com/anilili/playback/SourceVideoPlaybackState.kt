package com.anilili.playback

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.SourceVideoResult
import com.anilili.data.model.StreamItem
import com.anilili.data.model.SubtitleItem
import com.anilili.data.storage.AccountScope
import com.anilili.data.settings.DefaultQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class SourceVideoMedia(val session: LocalStreamProxy.SourceSession, val stream: StreamItem,
    subtitles: List<SubtitleItem>, sourceSubtitleCount: Int = 0) : AutoCloseable {
    private val captions = MutableStateFlow(subtitles.toList())
    val subtitleUpdates = captions.asStateFlow()
    val subtitles: List<SubtitleItem> get() = captions.value
    var sourceSubtitleCount: Int = sourceSubtitleCount
        private set
    fun updateSubtitles(items: List<SubtitleItem>, count: Int) {
        require(count >= sourceSubtitleCount); session.upstream.requireCurrent()
        sourceSubtitleCount = count; captions.value = items.toList()
    }
    override fun close() = session.close()
    override fun toString() = "SourceVideoMedia"
}

/** Playback data contains no activity, view model or UI callback. */
internal class SourceVideoState(val unit: SourceMediaUnit, val result: SourceVideoResult, val selected: Int,
    val media: SourceVideoMedia, val account: AccountScope, val stamp: Pair<String?, Long>, val startMs: Long,
    val title: String, val privateSession: Boolean, val previous: SourceMediaUnit? = null, val next: SourceMediaUnit? = null,
    val autoAdvanced: Boolean = false, val history: com.anilili.data.storage.SourceHistoryWrite? = null,
    val origin: com.anilili.data.storage.PhysicalProgressOrigin? = null,
    val requestedQuality: DefaultQuality = DefaultQuality.AUTO, val preferredDub: Boolean = false, manualSource: Boolean = false,
    val resumePlayWhenReady: Boolean? = null) {
    var manualSource: Boolean = manualSource
        private set
    fun selectManually() { manualSource = true }
    fun variant(index: Int, media: SourceVideoMedia, start: Long, manual: Boolean = manualSource, playWhenReady: Boolean? = resumePlayWhenReady) = SourceVideoState(unit, result, index,
        media, account, stamp, start, title, privateSession, previous, next, autoAdvanced, history, origin, requestedQuality, preferredDub, manual, playWhenReady)
    fun close() { PlaybackService.stopSourcePlayback(media.session.key); media.close() }
    override fun toString() = "SourceVideoState"
}
