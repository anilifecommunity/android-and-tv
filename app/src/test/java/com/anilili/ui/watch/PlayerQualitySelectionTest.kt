package com.anilili.ui.watch

import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import com.anilili.data.settings.DefaultQuality
import com.google.common.collect.ImmutableList
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerQualitySelectionTest {
    @Test
    fun `adaptive quality ceiling leaves bitrate fallback available`() {
        val original = TrackSelectionParameters.Builder()
            .setMaxVideoSize(1280, 720)
            .setViewportSize(720, 1600, true)
            .build()

        val capped = adaptiveVideoHeightCeiling(original, 1080)

        assertEquals(Int.MAX_VALUE, capped.maxVideoWidth)
        assertEquals(1080, capped.maxVideoHeight)
        assertEquals(720, capped.viewportWidth)
        assertEquals(1600, capped.viewportHeight)
        assertTrue(capped.overrides.isEmpty())
    }

    private fun videoGroup(id: String, vararg heights: Int) = TrackGroup(id, *heights.map { height ->
        Format.Builder().setId("$id-$height").setSampleMimeType("video/avc").setWidth(height * 16 / 9).setHeight(height).build()
    }.toTypedArray())
    private fun tracks(group: TrackGroup, support: IntArray = IntArray(group.length) { C.FORMAT_HANDLED }) = Tracks(ImmutableList.of(
        Tracks.Group(group, true, support, BooleanArray(group.length)),
    ))

    @Test fun `explicit resolution defaults select one rendition for each fresh episode group`() {
        assertTrue(DefaultQuality.P1080.selectsFixedRendition)
        for (id in listOf("episode-1", "episode-2", "movie")) {
            val group = videoGroup(id, 360, 720, 1080)
            val height = DefaultQuality.P1080.pickHeight(listOf(360, 720, 1080))!!
            val override = videoHeightOverride(tracks(group), height)!!
            assertSame(group, override.mediaTrackGroup)
            assertEquals(listOf(2), override.trackIndices)
        }
    }

    @Test fun `unavailable and unsupported heights do not create a false 1080p selection`() {
        val lower = videoGroup("lower-only", 480, 720)
        assertNull(videoHeightOverride(tracks(lower), 1080))
        val fallback = DefaultQuality.P1080.pickHeight(listOf(480, 720))!!
        assertEquals(listOf(1), videoHeightOverride(tracks(lower), fallback)!!.trackIndices)
        val group = videoGroup("unsupported-1080", 720, 1080)
        assertNull(videoHeightOverride(tracks(group, intArrayOf(C.FORMAT_HANDLED, C.FORMAT_UNSUPPORTED_TYPE)), 1080))
    }

    @Test fun `adaptive and low memory first run policies remain adaptive`() {
        assertFalse(DefaultQuality.AUTO.selectsFixedRendition)
        assertFalse(DefaultQuality.HIGHEST.selectsFixedRendition)
        assertFalse(DefaultQuality.P360.selectsFixedRendition)
        assertTrue(DefaultQuality.P720.selectsFixedRendition)
        assertTrue(DefaultQuality.P480.selectsFixedRendition)
    }

    @Test fun `a newly loaded quality URL uses its real tracks and the original preference`() {
        assertEquals(720, deferredVideoHeight(listOf(480, 720), 1080, DefaultQuality.P1080))
        assertEquals(360, deferredVideoHeight(listOf(360, 480, 720), 480, DefaultQuality.P360))
        assertEquals(2160, deferredVideoHeight(listOf(720, 1080, 2160), 1080, DefaultQuality.HIGHEST))
        assertEquals(1080, deferredVideoHeight(listOf(1080, 4320), 2160, null))
        assertNull(deferredVideoHeight(emptyList(), 1080, DefaultQuality.P1080))
        assertNull(deferredVideoHeight(listOf(720, 1080), 1080, DefaultQuality.AUTO))
    }
}
