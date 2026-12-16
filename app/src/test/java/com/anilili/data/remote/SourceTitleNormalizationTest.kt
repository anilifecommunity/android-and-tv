package com.anilili.data.remote

import com.anilili.data.extensions.extensionSha256
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceTitleNormalizationTest {
    @Test fun latinAccentsLigaturesAndAmpersandsMatchThePinnedSourceBehavior() {
        for ((source, plain) in listOf("Pokémon" to "Pokemon", "Shippūden" to "Shippuden", "Crème Brûlée" to "Creme Brulee",
            "Æsir Œuvre Straße Smør" to "Aesir Oeuvre Strasse Smor", "Above & Below" to "Above and Below",
            "Above ＆ Below" to "Above and Below", "Above ﹠ Below" to "Above and Below", "Poke\u0301mon" to "Pokemon",
            "ÁÀÂÄÃÅĀ ÉÈÊËĒ ÍÌÎÏĪ ÓÒÔÖÕØŌ ÚÙÛÜŪ ÑÇÝŸ" to "AAAAAAA EEEEE IIIII OOOOOOO UUUUU NCYY")) {
            assertEquals(NativeProviderParsers.normalize(plain), NativeProviderParsers.normalize(source))
            assertEquals(1.0, NativeProviderParsers.titleScore(source, plain), 0.0)
        }
    }

    @Test fun nonLatinTitlesRemainUsefulAndDistinctWithoutDiscardingSeasonIdentity() {
        assertEquals("進撃の巨人", NativeProviderParsers.normalize("進撃の巨人"))
        assertNotEquals(NativeProviderParsers.normalize("進撃の巨人"), NativeProviderParsers.normalize("呪術廻戦"))
        assertEquals(1.0, NativeProviderParsers.titleSelectionScore("進撃の巨人", "進撃の巨人"), 0.0)
        assertNotEquals(NativeProviderParsers.normalize("Reacher"), NativeProviderParsers.normalize("The Reluctant Preacher"))
        assertNotEquals(NativeProviderParsers.normalize("Attack on Titan"), NativeProviderParsers.normalize("Attack on Titan Season 3"))
        assertNotEquals(NativeProviderParsers.normalize("Movie (1999)"), NativeProviderParsers.normalize("Movie (2024)"))
        assertNotEquals(NativeProviderParsers.normalize("ヒ"), NativeProviderParsers.normalize("ピ"))
        assertEquals(0.0, NativeProviderParsers.titleScore("", "進撃の巨人"), 0.0)
    }

    @Test fun theSharedNormalizerMatchesItsPinnedAdaptationReceipt() {
        val receipt = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText()).jsonObject
        val port = receipt.getValue("titleNormalizationPorts").jsonArray.single().jsonObject
        assertEquals("6d919d3dd4b530dccd7027b5fbdbfe4a57b40ac0", port.getValue("upstreamBlob").jsonPrimitive.content)
        assertEquals(port.getValue("adaptedSha256").jsonPrimitive.content,
            extensionSha256(java.io.File("../" + port.getValue("target").jsonPrimitive.content).readBytes()))
    }
}
