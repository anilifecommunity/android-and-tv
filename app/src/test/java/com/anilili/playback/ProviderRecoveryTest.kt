package com.anilili.playback

import com.anilili.data.settings.ProviderFallback
import org.junit.Assert.*
import org.junit.Test

class ProviderRecoveryTest {
    @Test fun unknownPreferencesDoNotAuthorizeSearch() {
        for (value in listOf(null, "", "automatic", "AUTO", "true")) {
            assertEquals(ProviderFallback.ASSISTED, ProviderFallback.read(value))
        }
        ProviderFallback.entries.forEach { assertEquals(it, ProviderFallback.read(it.name)) }
    }

    @Test fun onlyAutomaticWithVerifiedEvidenceCanResume() {
        for (verified in listOf(true, false)) {
            assertEquals(RecoveryAction.RETRY_ONLY, ProviderFallback.DISABLED.recovery(verified))
            assertEquals(RecoveryAction.ASK, ProviderFallback.ASSISTED.recovery(verified))
        }
        assertEquals(RecoveryAction.ASK, ProviderFallback.AUTOMATIC.recovery(false))
        assertEquals(RecoveryAction.RESUME, ProviderFallback.AUTOMATIC.recovery(true))
    }

    @Test fun unknownOrGenericAudioNeverQualifies() {
        for (value in listOf(null, "", "und", "dub", "sub", "mul", "unknown", "zxx")) {
            assertFalse(compatibleTracks(value, value, emptyList(), emptyList()))
        }
        assertFalse(compatibleTracks("pt-BR", "pt-PT", emptyList(), emptyList()))
        assertFalse(compatibleTracks("ja", "en", listOf("en"), listOf("en")))
    }

    @Test fun languageAliasesRespectExplicitPreferencesAndRegions() {
        assertTrue(compatibleTracks("English", "eng", listOf("ja"), listOf("jpn"), "en", "jpn"))
        assertFalse(compatibleTracks("ja", "jpn", emptyList(), emptyList(), "eng"))
        assertFalse(compatibleTracks("en", "en", emptyList(), listOf("fr"), preferredSubtitle = "jpn"))
        assertFalse(compatibleTracks("en", "en", emptyList(), emptyList(), preferredSubtitle = "eng"))
        assertFalse(compatibleTracks("xxx", "xxx", emptyList(), emptyList()))
    }

    @Test fun earlierCaptionChoicesMustRemainAvailable() {
        assertTrue(compatibleTracks("JA", "ja", listOf("en", "fr"), listOf("fr", "en", "es")))
        assertFalse(compatibleTracks("ja", "ja", listOf("en", "fr"), listOf("en")))
        assertFalse(compatibleTracks("ja", "ja", listOf("und"), listOf("und")))
    }

    @Test fun resumeLabelsDoNotRoundUpOrWrapAfterAnHour() {
        assertEquals("00:00", recoveryTime(-1))
        assertEquals("14:32", recoveryTime(872999))
        assertEquals("1:04:02", recoveryTime(3842000))
    }

    @Test fun confirmationsAreDirectionalAndBounded() {
        val confirmed = ConfirmedDestinations<String>(2)
        confirmed.confirm("A", "A")
        assertNull(confirmed.destination("A"))
        confirmed.confirm("A", "B")
        assertEquals("B", confirmed.destination("A"))
        assertNull(confirmed.destination("B"))
        confirmed.confirm("C", "D")
        confirmed.confirm("A", "E")
        confirmed.confirm("F", "G")
        assertEquals("E", confirmed.destination("A"))
        assertNull(confirmed.destination("C"))
    }
}
