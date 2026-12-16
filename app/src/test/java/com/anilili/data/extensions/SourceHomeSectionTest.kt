package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceHomeSectionTest {
    private val source = NativeSourceDescription("a".repeat(64), null,
        NativeCloudStreamSelector("fixture.Home", "Fixture", "b".repeat(64)), 1,
        setOf(MediaKind.ANIME), listOf("en"), setOf("search"), "general")
    private val installation = InstalledExtensionSource(source.ownerKey, "https://repository.example/repo.json", source.identity,
        source.name, "1", 1, "c".repeat(64), 1, true, null)
    private val authority = SourceResourceAuthority(installation, "viewer", "d".repeat(64), "e".repeat(64))
    private val origin = SourceCatalogOrigin(installation.baseUrl, source, "viewer", authority.configurationSha256, authority)
    private fun section(id: String = "f".repeat(64), label: String = "Featured") = buildJsonObject { put("id", id); put("label", label) }
    private fun info(vararg rows: JsonElement) = buildJsonObject { put("homeSections", JsonArray(rows.toList())) }

    @Test fun optionalMetadataRetainsOriginalAuthorityAndAllowsDuplicateLabelsWithDistinctSelectors() {
        assertTrue(decodeSourceHomeSections(origin, JsonPrimitive(42)).isEmpty())
        assertTrue(decodeSourceHomeSections(origin, buildJsonObject { put("name", "Legacy source") }).isEmpty())
        val rows = decodeSourceHomeSections(origin, info(section(), section("0".repeat(64))))
        assertEquals(listOf("Featured", "Featured"), rows.map { it.label })
        assertTrue(rows.all { it.authority === authority })
        assertEquals(listOf("f".repeat(64), "0".repeat(64)), rows.map { it.id })
    }

    @Test fun malformedUnboundedDuplicateOrPrivateRequestMetadataIsRejected() {
        val cases = listOf(info(section(), section()), info(section("not-a-selector")), info(section(label = "")),
            info(section(label = "line\nbreak")), info(section(label = "x".repeat(161))),
            info(JsonObject(section() + ("data" to JsonPrimitive("private-request")))),
            buildJsonObject { put("homeSections", JsonPrimitive("invalid")) },
            buildJsonObject { put("homeSections", JsonArray(List(129) { section() })) })
        for (value in cases) assertTrue(runCatching { decodeSourceHomeSections(origin, value) }.isFailure)
    }
}
