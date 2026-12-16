package com.anilili.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.*

/** Reuse the existing player/data-source/DRM owners for typed split video and external audio. */
@UnstableApi
@Suppress("DEPRECATION")
internal class SourceMediaSourceFactory(private val delegate: MediaSource.Factory, private val dataSource: DataSource.Factory,
    private val activeSource: () -> String?) : MediaSource.Factory by delegate {
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val key = activeSource() ?: return delegate.createMediaSource(mediaItem)
        val local = requireNotNull(mediaItem.localConfiguration)
        val components = LocalStreamProxy.sourceComposition(key, local.uri.toString()) ?: return delegate.createMediaSource(mediaItem)
        val withoutSubtitles = mediaItem.buildUpon().setSubtitleConfigurations(emptyList()).build()
        fun merge(main: MediaSource, startUs: Long, durationUs: Long?): MediaSource {
            val sources = mutableListOf(main)
            components.audio.forEach { audio ->
                val item = MediaItem.Builder().setUri(audio.uri).setMimeType(audio.mimeType).setDrmConfiguration(local.drmConfiguration)
                if (durationUs != null) item.setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startUs / 1000).setEndPositionMs((startUs + durationUs) / 1000).setAllowUnseekableMedia(true).build())
                sources += delegate.createMediaSource(item.build())
            }
            local.subtitleConfigurations.forEach { subtitle ->
                // Each split video period gets the matching slice of the unit's global captions.
                val captions = SingleSampleMediaSource.Factory(dataSource).setLoadErrorHandlingPolicy(StreamRefusalLoadErrorPolicy())
                    .createMediaSource(subtitle, C.TIME_UNSET)
                sources += if (durationUs == null) captions else ClippingMediaSource(captions, startUs, startUs + durationUs)
            }
            return if (sources.size == 1) main else MergingMediaSource(true, false, *sources.toTypedArray())
        }
        if (components.parts.isEmpty()) return merge(delegate.createMediaSource(withoutSubtitles), 0L, null)
        return ConcatenatingMediaSource2.Builder().setMediaItem(withoutSubtitles).apply {
            var startUs = 0L
            components.parts.forEach { part ->
                val duration = requireNotNull(part.durationUs)
                val item = withoutSubtitles.buildUpon().setUri(part.uri).setMimeType(part.mimeType).build()
                add(merge(delegate.createMediaSource(item), startUs, duration), maxOf(1L, duration / 1000))
                startUs += duration
            }
        }.build()
    }
}
