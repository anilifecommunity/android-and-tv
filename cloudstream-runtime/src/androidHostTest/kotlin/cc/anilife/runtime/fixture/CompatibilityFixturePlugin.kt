package cc.anilife.runtime.fixture

import android.content.Context
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.DataStore.setKey
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink

/** Local, network-free binary fixture; never shipped as an installable provider. */
class CompatibilityFixturePlugin : Plugin() {
    override fun load(context: Context) {
        CloudStreamApp.setContext(context)
        context.setKey("fixture", "server", "initial")
        openSettings = { it.setKey("fixture", "server", "selected") }
        registerMainAPI(Provider())
        registerExtractorAPI(Extractor())
    }

    class Provider : MainAPI() {
        override var name = "Compatibility fixture"
        override var mainUrl = "https://example.invalid"
    }

    class Extractor : ExtractorApi() {
        override val name = "Compatibility fixture"
        override val mainUrl = "https://example.invalid"
        override val requiresReferer = false
        override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink> =
            listOf(newExtractorLink(name, name, "$mainUrl/master.m3u8", ExtractorLinkType.M3U8))
    }
}
