package com.anilili.data.extensions

import android.app.Application
import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class KotatsuBundledInventoryTest {
    private fun bytes() = File("src/main/assets/extensions/kotatsu-sources.json").readBytes()

    @Test fun packagedPublicMetadataIsTheExactQualifiedCompiledInventory() {
        val bytes = bytes()
        val inventory = KotatsuBundledInventory.decode(bytes)
        assertEquals(1376, inventory.sources.size)
        assertEquals(393, inventory.sources.count { it.broken })
        inventory.sources.forEach { assertSame(it, inventory.source(it.ownerKey)) }
        assertEquals(Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)), KotatsuCompiledCatalog.load().inventoryReceipt())
        val upstream = Json.parseToJsonElement(File("../licenses/kotatsu-parsers/UPSTREAM.json").readText()).jsonObject
        assertEquals(KOTATSU_BINARY_SHA256, upstream.getValue("binaryArtifact").jsonObject.getValue("jarSha256").jsonPrimitive.content)
    }

    @Test fun changedAssetsAndForgedMetadataOwnersAreRejectedWithoutInventingSources() {
        val raw = bytes()
        assertTrue(runCatching { KotatsuBundledInventory.decode(raw + ' '.code.toByte()) }.isFailure)
        assertTrue(runCatching { KotatsuBundledInventory.decode(ByteArray(3 * 1024 * 1024 + 1)) }.isFailure)
        val row = Json.parseToJsonElement(raw.toString(Charsets.UTF_8)).jsonObject.getValue("sources").jsonArray.first().jsonObject
        val forged = JsonObject(row + ("ownerKey" to JsonPrimitive("f".repeat(64))))
        assertTrue(runCatching { KotatsuSourceMetadata.fromReceipt(forged) }.isFailure)
    }
}
