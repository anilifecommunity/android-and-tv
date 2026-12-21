package com.anilili.data.settings

import org.junit.Assert.*
import org.junit.Test

class SourceHomeChoicesTest {
    @Test fun eachModeRemembersItsOwnCatalogueWithoutGrantingAuthority() {
        val choices = mapOf(ContentMode.COMICS to "a".repeat(64), ContentMode.MOVIE_TV to "b".repeat(64))
        assertEquals(choices, decodeSourceHomeChoices(encodeSourceHomeChoices(choices)))
        assertEquals("a".repeat(64), decodeSourceHomeChoices(encodeSourceHomeChoices(choices + (ContentMode.MOVIE_TV to "c".repeat(64))))[ContentMode.COMICS])
        assertTrue(decodeSourceHomeChoices(null).isEmpty())
        assertTrue(decodeSourceHomeChoices("").isEmpty())
    }

    @Test fun malformedDuplicateUnknownAndUnboundedRestoredChoicesCannotBecomeSourceSelections() {
        for (raw in listOf("novel:${"a".repeat(64)}", "comics:invalid", "comics:${"a".repeat(64)},comics:${"b".repeat(64)}",
            "comics:${"a".repeat(64)}:extra", "x".repeat(257))) assertTrue(raw, decodeSourceHomeChoices(raw).isEmpty())
        assertTrue(runCatching { encodeSourceHomeChoices(mapOf(ContentMode.COMICS to "invalid")) }.isFailure)
    }
}
