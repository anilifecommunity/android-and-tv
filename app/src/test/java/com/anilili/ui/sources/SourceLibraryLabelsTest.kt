package com.anilili.ui.sources

import com.anilili.data.model.MediaKind
import org.junit.Assert.*
import org.junit.Test

class SourceLibraryLabelsTest {
    @Test fun readingAndVideoStatusesRetainTheirOwnMeaning() {
        for (kind in listOf(MediaKind.MANGA, MediaKind.COMIC, MediaKind.NOVEL)) {
            assertEquals("Reading", sourceLibraryStatusLabel(kind, "CURRENT"))
            assertEquals("Plan to read", sourceLibraryStatusLabel(kind, "PLANNING"))
            assertEquals("Re-reading", sourceLibraryStatusLabel(kind, "REPEATING"))
        }
        for (kind in listOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV)) {
            assertEquals("Watching", sourceLibraryStatusLabel(kind, "CURRENT"))
            assertEquals("Watchlist", sourceLibraryStatusLabel(kind, "PLANNING"))
        }
        assertEquals("Completed", sourceLibraryStatusLabel(MediaKind.MOVIE, "COMPLETED"))
        assertEquals("Not listed", sourceLibraryStatusLabel(MediaKind.TV, null))
        assertEquals("In progress", sourceLibraryStatusLabel(null, "CURRENT"))
    }
}
