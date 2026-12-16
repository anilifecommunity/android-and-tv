package com.anilili.data.extensions.fixture

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorApi

/** Network-free JVM archive fixture. Never packaged as a source or used to claim DEX proof. */
class TrustedNativeFixturePlugin : Plugin() {
    private var owner: Context? = null

    init {
        val context = com.lagradost.cloudstream3.CloudStreamApp.getContext()
        val prefs = context?.getSharedPreferences("native_fixture", Context.MODE_PRIVATE)
        if (prefs?.getBoolean("capture_owner", false) == true) NativeFixtureCapture.owner = this
        if (prefs?.getBoolean("constructor_parent", false) == true) {
            registerMainAPI(com.lagradost.cloudstream3.metaproviders.TraktProvider())
            registerExtractorAPI(com.lagradost.cloudstream3.extractors.Mediafire())
            val existing = com.lagradost.cloudstream3.APIHolder.allProviders.withLock {
                com.lagradost.cloudstream3.APIHolder.allProviders.first { it.mainUrl == "https://unrelated.example.invalid" }
            }
            registerMainAPI(existing)
            registerExtractorAPI(com.lagradost.cloudstream3.utils.extractorApis.first())
            check(!prefs.getBoolean("throw_constructor", false)) { "fixture constructor failure" }
        }
    }

    override fun load(context: Context) {
        owner = context
        NativeFixtureCapture.loadEntered?.countDown()
        NativeFixtureCapture.loadGate?.let { check(it.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "fixture load gate timed out" } }
        val prefs = context.getSharedPreferences("native_fixture", Context.MODE_PRIVATE)
        if (prefs.getBoolean("settings_ui", false)) openSettings = { ui ->
            check(ui is android.app.Activity) { "Settings need the actual Activity" }
            val settings = com.lagradost.cloudstream3.CloudStreamApp.getContext()
                ?.getSharedPreferences("native_fixture", Context.MODE_PRIVATE) ?: error("No owned settings context")
            check(settings.getBoolean("valid", false))
            settings.edit().putInt("settings_opened", settings.getInt("settings_opened", 0) + 1).commit()
            NativeFixtureCapture.settingsActivity = ui
            check(!settings.getBoolean("throw_settings", false)) { "fixture settings failure" }
        }
        if (prefs.getBoolean("sdk_write", false)) com.lagradost.cloudstream3.CloudStreamApp.setKey("login", "staged-native-fixture")
        check(!prefs.getBoolean("needs_resources", false) || resources != null)
        registerMainAPI(First())
        registerMainAPI(Second())
        if (prefs.getBoolean("repeat_provider_class", false)) registerMainAPI(First().apply {
            name = "Configured clone"; mainUrl = "https://clone.example.invalid"
        })
        registerExtractorAPI(Extractor())
        if (prefs.getBoolean("invalidate_on_load", false)) prefs.edit().putBoolean("valid", false).commit()
        check(!prefs.getBoolean("throw_load", false)) { "fixture load failure" }
    }

    override fun beforeUnload() {
        val prefs = owner?.getSharedPreferences("native_fixture", Context.MODE_PRIVATE) ?: return
        prefs.edit().putInt("unloads", prefs.getInt("unloads", 0) + 1).commit()
        check(!prefs.getBoolean("throw_unload", false)) { "fixture unload failure" }
    }

    class First : MainAPI() {
        override var name = "Shared display name"
        override var mainUrl = "https://first.example.invalid"
        override val hasMainPage = true
        override val mainPage = listOf(MainPageData("Featured", "private-home-one", true), MainPageData("Featured", "private-home-two", false))
        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
            val section = when (request.data) {
                "private-home-one" -> { check(request.horizontalImages); 1 }
                "private-home-two" -> { check(!request.horizontalImages); 2 }
                else -> error("Unexpected native home request")
            }
            return newHomePageResponse(request, listOf(newMovieSearchResponse("Section $section page $page",
                "$mainUrl/section/$section/$page", TvType.AnimeMovie)), hasNext = page == 1)
        }
        override suspend fun search(query: String): List<SearchResponse> {
            if (query == "catalogue-query") return listOf(newMovieSearchResponse("Native anime film", "https://first.example.invalid/film", TvType.AnimeMovie))
            check(query == "fixture-query")
            return emptyList()
        }
        override suspend fun load(url: String): LoadResponse = newMovieLoadResponse("Native anime film", url, TvType.AnimeMovie, "fixture-video")
        override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit,
            callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit): Boolean {
            check(data == "fixture-video")
            NativeFixtureCapture.videoGate?.let { gate ->
                callback(com.lagradost.cloudstream3.utils.newExtractorLink("fixture", "720p", "https://video.example/720.m3u8",
                    com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8) { quality = 720 })
                try { gate.await() } finally { NativeFixtureCapture.videoDrained = true }
            }
            subtitleCallback(newSubtitleFile("English", "https://subtitles.example/en.vtt") { headers = mapOf("Cookie" to "native-subtitle-fixture") })
            callback(com.lagradost.cloudstream3.utils.newExtractorLink("fixture", "1080p", "https://video.example/master.m3u8",
                com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8) { quality = 1080 })
            return true
        }
    }
    class Second : MainAPI() {
        override var name = "Shared display name"
        override var mainUrl = "https://second.example.invalid"
    }
    class Extractor : ExtractorApi() {
        override val name = "Owned fixture extractor"
        override val mainUrl = "https://extractor.example.invalid"
        override val requiresReferer = false
    }
}
