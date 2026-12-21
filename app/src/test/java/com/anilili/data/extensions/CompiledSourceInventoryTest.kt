package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.settings.CompiledSourceChoice
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real inventory JSON uses Android JsonReader, as in the production asset loader. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CompiledSourceInventoryTest {
    @Test fun compiledCatalogueKeepsDefaultRemovedUnavailableLanguageAndAdultStatesWithoutInventingOffers() {
        val catalogue = KotatsuBundledInventory.decode(File("src/main/assets/extensions/kotatsu-sources.json").readBytes())
        val descriptions = catalogue.sources.map { KotatsuSourceDescription(it, catalogue.version, catalogue.revision) }
        val installed = descriptions.first { !it.metadata.broken && it.visibility != "adult" && it.humanLanguages == listOf("en") }
        val removed = descriptions.first { !it.metadata.broken && it.visibility != "adult" && it.humanLanguages == listOf("ko") }
        val unavailable = descriptions.first { it.metadata.broken && it.visibility != "adult" }
        val adult = descriptions.first { !it.metadata.broken && it.visibility == "adult" }
        val entries = listOf(CompiledSourceInventory("viewer", installed, CompiledSourceChoice()),
            CompiledSourceInventory("viewer", removed, CompiledSourceChoice(false, 2)),
            CompiledSourceInventory("viewer", unavailable, CompiledSourceChoice()),
            CompiledSourceInventory("viewer", adult, CompiledSourceChoice()))
        val rows = sourceInventory(emptyList(), emptyList(), emptyMap(), true, compiled = entries).filter { it.compiled != null }
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.offers.isEmpty() && it.native == null && it.supportsContent(ContentSelection(ContentMode.COMICS)) })
        assertTrue(rows.none { it.supportsContent(ContentSelection()) || it.matches(SourceCategory.STREAMING, "", false, "") })
        assertEquals(listOf(installed.ownerKey), rows.filter { it.matches(SourceCategory.MANGA, "kotatsu", true, "en") }.map { it.key })
        val removedRow = rows.single { it.key == removed.ownerKey }
        assertNull(removedRow.installation); assertEquals(2L, removedRow.compiled!!.choice.lifecycle)
        assertTrue(removedRow.matches(SourceCategory.MANGA, "", false, "ko")); assertFalse(removedRow.matches(SourceCategory.MANGA, "", true, "ko"))
        assertNull(rows.single { it.key == unavailable.ownerKey }.installation)
        assertEquals(4, sourceInventory(emptyList(), emptyList(), emptyMap(), false, compiled = entries).count { it.compiled != null })
        val restored = CompiledSourceInventory("viewer", removed, CompiledSourceChoice(true, 3))
        assertEquals(removed.ownerKey, restored.installation!!.ownerKey)
        assertEquals(3L, restored.installation.lifecycle)
    }
}
