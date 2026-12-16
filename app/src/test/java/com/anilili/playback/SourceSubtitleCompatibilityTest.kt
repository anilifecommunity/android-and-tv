package com.anilili.playback

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceSubtitleCompatibilityTest {
    private val output = object : TextOutput { override fun onCues(cueGroup: CueGroup) = Unit }
    private val stream = object : SampleStream {
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int) = C.RESULT_NOTHING_READ
        override fun skipData(positionUs: Long) = 0
    }
    private fun enable(renderer: Renderer, format: Format) = renderer.enable(RendererConfiguration.DEFAULT, arrayOf(format), stream,
        0L, false, true, 0L, 0L, MediaSource.MediaPeriodId("source-subtitle-fixture"))
    private fun release(renderer: Renderer) {
        if (renderer.state == Renderer.STATE_ENABLED) renderer.disable()
        renderer.release(); SubtitleDelay.reset()
    }

    @Test fun pinnedMedia3DefaultRejectsSidecarSamplesWithoutCompatibility() {
        val renderer = TextRenderer(output, null)
        try {
            enable(renderer, Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs(MimeTypes.TEXT_VTT)
                .setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE).build())
            assertTrue(runCatching { renderer.replaceStream(arrayOf(Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).build()), stream,
                0L, 0L, MediaSource.MediaPeriodId("source-subtitle-fixture")) }.isFailure)
        } finally { release(renderer) }
    }

    @Test fun actualHouseRendererAcceptsBothSidecarSamplesAndModernCueTracks() {
        val formats = listOf(Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).build(),
            Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs(MimeTypes.TEXT_VTT)
                .setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE).build())
        for (format in formats) {
            val renderer = sourceCompatibleTextRenderer(TextRenderer(output, null))
            try {
                enable(renderer, format); renderer.render(1_000_000L, 1_000_000L)
                assertEquals(Renderer.STATE_ENABLED, renderer.state)
            } finally { release(renderer) }
        }
    }
}
