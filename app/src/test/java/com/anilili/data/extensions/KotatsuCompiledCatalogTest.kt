package com.anilili.data.extensions

import android.app.Application
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class KotatsuCompiledCatalogTest {
    @Test fun actualPinnedBundleEnumeratesUniqueOriginalOwnersWithoutCreatingAnyParserOrContext() {
        val catalogue = KotatsuCompiledCatalog.load()
        assertTrue(catalogue.sources.size > 100)
        assertEquals(catalogue.sources.size, catalogue.sources.map { it.sourceId }.distinct().size)
        assertEquals(catalogue.sources.size, catalogue.sources.map { it.ownerKey }.distinct().size)
        catalogue.sources.forEach { entry ->
            assertEquals(entry.originalName, catalogue.source(entry.originalName).name)
            assertTrue(EXTENSION_ID.matches(entry.sourceId)); assertTrue(EXTENSION_HASH.matches(entry.ownerKey))
        }
        assertTrue(runCatching { catalogue.source("not-a-source") }.exceptionOrNull() is IllegalArgumentException)
        val receipt = catalogue.inventoryReceipt()
        assertEquals(catalogue.sources.size, receipt.getValue("sources").jsonArray.size)
        val upstream = Json.parseToJsonElement(File("../licenses/kotatsu-parsers/UPSTREAM.json").readText()).jsonObject
        assertEquals(KOTATSU_SOURCE_REVISION, upstream.getValue("revision").jsonPrimitive.content)
        val output = File("build/reports/kotatsu/compiled-inventory.json")
        output.parentFile.mkdirs(); output.writeText(receipt.toString())
    }

    @Test fun displayAndClassificationChangesDoNotReplaceAnOriginalSourceOwner() {
        fun metadata(name: String, title: String, locale: String, type: ContentType) =
            KotatsuSourceMetadata(object : ParserMangaSource(name, title, locale, type, false) {})
        val before = metadata("ORIGINAL_SOURCE", "Old title", "en", ContentType.MANGA)
        val updated = metadata("ORIGINAL_SOURCE", "Updated title", "ko", ContentType.MANHWA)
        assertEquals(before.sourceId, updated.sourceId); assertEquals(before.ownerKey, updated.ownerKey)
        assertNotEquals(before.ownerKey, metadata("ANOTHER_SOURCE", "Old title", "en", ContentType.MANGA).ownerKey)
    }
}
