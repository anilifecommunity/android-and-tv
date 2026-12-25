package com.anilili.ui.sources

import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import com.anilili.playback.ConfirmedDestinations
import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test

class SourceRecoveryTest {
    private fun source(audio: SourceVideoAudio, language: String?) = SourceVideoSource(
        "https://video.example/stream", "720p", null, SourceVideoContainer.HLS, Headers.Builder().build(),
        audio, language, emptyList(), null, null,
    )

    @Test fun categoryAndAudioMustBothBeKnown() {
        val dub = source(SourceVideoAudio.DUB, "en")
        assertTrue(matchingTracks(dub, source(SourceVideoAudio.DUB, "English")))
        assertFalse(matchingTracks(dub, source(SourceVideoAudio.SUB, "en")))
        assertFalse(matchingTracks(dub, source(SourceVideoAudio.DUB, null)))
        assertFalse(matchingTracks(dub, source(SourceVideoAudio.UNKNOWN, "en")))
        assertFalse(matchingTracks(dub, dub, preferredSubtitle = "jpn"))
    }

    @Test fun automaticConfirmationCannotFollowAnAccountOrEditionChange() {
        val from = RecoveryUnit(AccountScope("profile", null), "one", 1, "config",
            MediaUnitRef(MediaTarget(MediaKind.TV, "tmdb-tv-11"), "ep12"), 1, "12", "TV", "Episode 12")
        val to = from.copy(owner = "two")
        val confirmed = ConfirmedDestinations<RecoveryUnit>()
        confirmed.confirm(from, to)
        assertEquals(to, confirmed.destination(from))
        for (other in listOf(from.copy(account = AccountScope("other", null)), from.copy(lifecycle = 2),
            from.copy(configuration = "other"), from.copy(episode = "13"), from.copy(season = 2),
            from.copy(format = "OVA"), from.copy(unit = from.unit.copy(unitId = "special")),
            from.copy(title = "Extended edition"))) {
            assertNull(confirmed.destination(other))
        }
    }
}
