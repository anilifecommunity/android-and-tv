package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class SourceTileBoundsTest {
    @Test fun nativeAdaptationMatchesPinnedReceipt() {
        val ports = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("tilePorts").jsonArray.map { it.jsonObject }
        assertEquals(listOf("2bb975cfc09a32748ba0952a82968604731fc5fb38ce80170396e99e87672c0e",
            "0171fe8f7b005e6f9f53183c144e7db7e9d577baba773eb2b8184bcba5aa5041", "f2a85ec79b8929fe5721bc8b9829533ce16d323902878e5a08caa981703d3167"),
            ports.map { it.getValue("originalSha256").jsonPrimitive.content })
        ports.forEach { port ->
            assertEquals(port.getValue("adaptedSha256").jsonPrimitive.content,
                com.anilili.data.extensions.extensionSha256(java.io.File("../" + port.getValue("target").jsonPrimitive.content).readBytes()))
        }
    }

    @Test fun edgeTilesClampAndNegativeOriginsIntersect() {
        assertEquals(SourceTileBounds(900, 900, 1000, 1000, 1), sourceTileBounds(900, 900, 512, 512, 1000, 1000, 1))
        assertEquals(SourceTileBounds(0, 0, 20, 30, 2), sourceTileBounds(-10, -20, 30, 50, 1000, 1000, 2))
        assertNull(sourceTileBounds(-100, 0, 10, 10, 1000, 1000, 1))
    }

    @Test fun malformedRegionsAndNonPowerSamplesAreRefused() {
        for (sample in listOf(0, -1, 3, 5, Int.MIN_VALUE)) assertNull(sourceTileBounds(0, 0, 100, 100, 1000, 1000, sample))
        assertNull(sourceTileBounds(0, 0, 0, 100, 1000, 1000, 1))
        assertNull(sourceTileBounds(0, 0, 100, -1, 1000, 1000, 1))
        assertNull(sourceTileBounds(1000, 0, 100, 100, 1000, 1000, 1))
    }

    @Test fun overflowAndDecodedPixelBudgetStayBounded() {
        assertNull(sourceTileBounds(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, 1000, 1000, 1))
        assertEquals(SourceTileBounds(1, 2, 1000, 1000, 1), sourceTileBounds(1, 2, Int.MAX_VALUE, Int.MAX_VALUE, 1000, 1000, 1))
        assertNotNull(sourceTileBounds(0, 0, 1024, 1024, 100_000, 100_000, 1))
        assertNull(sourceTileBounds(0, 0, 1025, 1024, 100_000, 100_000, 1))
        assertNull(sourceTileBounds(0, 0, 2049, 2048, 100_000, 100_000, 2))
        assertNotNull(sourceTileBounds(0, 0, 100_000, 100_000, 100_000, 100_000, 128))
    }
}
