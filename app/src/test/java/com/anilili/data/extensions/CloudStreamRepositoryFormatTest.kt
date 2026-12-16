package com.anilili.data.extensions

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CloudStreamRepositoryFormatTest {
    private val address = "https://repository.example/Build/repo.json"
    private val list = "https://catalogue.example/plugins.json"
    private fun row(id: String = "FixturePlugin", name: String = "Shared name", version: JsonElement? = JsonPrimitive(7)) = buildJsonObject {
        put("internalName", id); put("name", name); put("url", "https://download.example/fixture.cs3?temporary=private-fixture")
        version?.let { put("version", it) }; put("language", "en")
        put("tvTypes", buildJsonArray { add("Anime"); add("AnimeMovie") })
    }
    private suspend fun repository(url: String = address, lists: List<String> = listOf(list)) = CloudStreamRepositoryFormat.manifest(url,
        buildJsonObject { put("name", "Fixture repo"); put("manifestVersion", 1); put("pluginLists", JsonArray(lists.map(::JsonPrimitive))) }.toString().toByteArray())
    private suspend fun parse(rows: List<JsonElement>, url: String = address): List<CloudStreamPluginOffer> =
        CloudStreamRepositoryFormat.plugins(repository(url), list, JsonArray(rows).toString().toByteArray())

    @Test fun nativeRepositoryAdaptationRetainsItsExactPinnedReceipt() {
        val receipt = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText()).jsonObject
        val row = receipt.getValue("nativeEnginePorts").jsonArray.map { it.jsonObject }.single {
            it.getValue("target").jsonPrimitive.content.endsWith("/CloudStreamRepositoryFormat.kt")
        }
        assertEquals("a2a361122b9b39df4b9d01206a3a126ee75669f6", row.getValue("upstreamBlob").jsonPrimitive.content)
        assertEquals(row.getValue("adaptedSha256").jsonPrimitive.content,
            extensionSha256(java.io.File("src/main/java/com/anilili/data/extensions/CloudStreamRepositoryFormat.kt").readBytes()))
    }

    @Test fun nativeManifestAndPluginFieldsSurviveWithoutExecutionOrTrustClaims() = runBlocking<Unit> {
        val repo = repository()
        assertEquals(address, repo.url); assertEquals("Fixture repo", repo.name)
        assertEquals(listOf(list), repo.pluginLists); assertTrue(EXTENSION_HASH.matches(repo.metadataSha256))
        val item = parse(listOf(row())).single()
        assertEquals("FixturePlugin", item.internalName); assertTrue(item.explicitPackageIdentity)
        assertEquals(7, item.declaredVersion); assertEquals("en", item.language)
        assertEquals(listOf("Anime", "AnimeMovie"), item.tvTypes)
        assertEquals(address, item.repositoryUrl); assertEquals(list, item.listUrl)
        assertFalse(item.toString().contains("private-fixture")); assertFalse(repo.toString().contains(address))
    }

    @Test fun missingNamesAndLegacyVersionSentinelsRemainTruthfulMetadata() = runBlocking<Unit> {
        val repo = CloudStreamRepositoryFormat.manifest(address,
            """{"description":"first\nsecond","pluginLists":["$list","$list"]}""".toByteArray())
        assertEquals("repository.example", repo.name); assertEquals("first\nsecond", repo.description)
        assertEquals(1, repo.pluginLists.size)
        val legacy = JsonObject(row(version = null).filterKeys { it != "internalName" })
        val item = parse(listOf(legacy)).single()
        assertEquals("Shared name", item.internalName); assertFalse(item.explicitPackageIdentity); assertNull(item.declaredVersion)
        assertEquals(-1, parse(listOf(row(version = JsonPrimitive(-1)))).single().declaredVersion)
        assertEquals(0, parse(listOf(row(version = JsonPrimitive("0")))).single().declaredVersion)
    }

    @Test fun sameNamesAndVersionsCannotCollapseRepositoryOrPackageOwnership() = runBlocking<Unit> {
        val one = parse(listOf(row())).single()
        val fork = parse(listOf(row()), "https://other.example/Build/repo.json").single()
        val pathCase = parse(listOf(row()), "https://repository.example/build/repo.json").single()
        val another = parse(listOf(row("OtherPlugin"))).single()
        assertNotEquals(one.packageKey, fork.packageKey); assertNotEquals(one.packageKey, pathCase.packageKey)
        assertNotEquals(one.packageKey, another.packageKey)
        assertTrue(listOf(one.packageKey, one.offerKey).all(EXTENSION_HASH::matches))
    }

    @Test fun exactDuplicateOffersCollapseWhileConflictingVersionsAndListsRemainReviewable() = runBlocking<Unit> {
        val rows = parse(listOf(row(), row(), row(version = JsonPrimitive(8))))
        assertEquals(2, rows.size); assertEquals(1, rows.map { it.packageKey }.distinct().size)
        assertEquals(2, rows.map { it.offerKey }.distinct().size)
        val otherList = "https://catalogue.example/alternative.json"
        val repo = repository(lists = listOf(list, otherList))
        val alternate = CloudStreamRepositoryFormat.plugins(repo, otherList, JsonArray(listOf(row())).toString().toByteArray()).single()
        assertEquals(rows.first().packageKey, alternate.packageKey); assertNotEquals(rows.first().offerKey, alternate.offerKey)
    }

    @Test fun nativeIdentifiersNeverBecomeCachePaths() = runBlocking<Unit> {
        val item = parse(listOf(row("../../outside"))).single()
        assertEquals("../../outside", item.internalName)
        assertTrue(EXTENSION_HASH.matches(item.packageKey)); assertFalse(item.packageKey.contains('/'))
    }

    @Test fun malformedOrTrailingNativeJsonCannotReplaceAUsableCatalogueWithAnEmptyOne() = runBlocking<Unit> {
        val repo = repository()
        for (json in listOf("[] , \"other\":[]", """[{"name":"One","name":"Two","url":"https://download.example/a.cs3"}]""",
            """[{"internalName":"Fixture"}]""", """[{"url":"https://download.example/a.cs3","name":"Fixture","version":1.5}]""")) {
            assertTrue(runCatching { CloudStreamRepositoryFormat.plugins(repo, list, json.toByteArray()) }.isFailure)
        }
        assertTrue(runCatching { CloudStreamRepositoryFormat.plugins(repo, "https://other.example/list.json", "[]".toByteArray()) }.isFailure)
    }

    @Test fun unsafeRepositoryAndPackageUrlsDoNotEnterNativeOffers() = runBlocking<Unit> {
        for (url in listOf("http://repository.example/repo.json", "https://localhost/repo.json", "https://user:secret@repository.example/repo.json",
            "https://repository.example/repo.json?key=secret", "https://repository.example/repo.json#fragment")) {
            assertTrue(runCatching { repository(url) }.isFailure)
        }
        for (url in listOf("file:///tmp/a.cs3", "http://download.example/a.cs3", "https://127.0.0.1/a.cs3", "https://download.example/a.cs3#fragment")) {
            val item = JsonObject(row() + ("url" to JsonPrimitive(url)))
            assertTrue(runCatching { parse(listOf(item)) }.isFailure)
        }
        val privateInput = JsonObject(row() + ("url" to JsonPrimitive("https://user:private-password@:")))
        val failure = runCatching { parse(listOf(privateInput)) }.exceptionOrNull()
        assertNotNull(failure); assertFalse(failure!!.message.orEmpty().contains("private-password"))
    }

    @Test fun nativeMetadataSizesAndCountsStayBounded() = runBlocking<Unit> {
        val repo = repository()
        assertTrue(runCatching { CloudStreamRepositoryFormat.plugins(repo, list, ByteArray(1024 * 1024 + 1)) }.isFailure)
        assertTrue(runCatching { parse(List(5001) { row() }) }.isFailure)
        assertTrue(runCatching { repository(lists = List(65) { "https://catalogue.example/list$it.json" }) }.isFailure)
    }
}
