package com.anilili.playback

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.extensions.SourceVideoResult
import com.anilili.data.model.StreamItem
import com.anilili.data.model.SubtitleItem
import com.anilili.data.storage.AccountScope

internal class SourceVideoMedia(val session: LocalStreamProxy.SourceSession, val stream: StreamItem,
    val subtitles: List<SubtitleItem>) : AutoCloseable {
    override fun close() = session.close()
    override fun toString() = "SourceVideoMedia"
}

/** Playback data contains no activity, view model or UI callback. */
internal class SourceVideoState(val unit: SourceMediaUnit, val result: SourceVideoResult, val selected: Int,
    val media: SourceVideoMedia, val account: AccountScope, val stamp: Pair<String?, Long>, val startMs: Long,
    val title: String, val privateSession: Boolean, val previous: SourceMediaUnit? = null, val next: SourceMediaUnit? = null,
    val autoAdvanced: Boolean = false, val history: com.anilili.data.storage.SourceHistoryWrite? = null,
    val origin: com.anilili.data.storage.PhysicalProgressOrigin? = null) {
    fun close() { PlaybackService.stopSourcePlayback(media.session.key); media.close() }
    override fun toString() = "SourceVideoState"
}
