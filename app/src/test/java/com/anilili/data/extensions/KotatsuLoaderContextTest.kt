package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import com.anilili.data.auth.SecureTokenStore
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.*
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.model.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(NativeSourceTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class KotatsuLoaderContextTest {
    private val application get() = RuntimeEnvironment.getApplication()
    private var profile = "viewer"
    private lateinit var storage: NativeSourcePreferences
    private val source = object : ParserMangaSource("FIXTURE", "Fixture", "en", ContentType.MANGA, false) {}
    private val other = object : ParserMangaSource("OTHER", "Other", "en", ContentType.MANGA, false) {}
    private val bundle = object : ParsersBundle {
        override val apiVersion = 1
        override val version = 1L
        override val revision = KOTATSU_SOURCE_REVISION
        override val sources = listOf(source, other)
        override fun findSource(name: String) = sources.firstOrNull { it.name == name }
        override fun newParser(source: ParserMangaSource, context: MangaLoaderContext): MangaParser = error("No parser creation in context fixture")
        override suspend fun resolveLink(context: MangaLoaderContext, link: HttpUrl): Manga? = error("Broad resolver must not run in a selected-source context")
    }
    @Before fun open() {
        application.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        storage = NativeSourcePreferences(application) { profile }
    }
    private fun lease() = storage.open(profile, KotatsuSourceMetadata(source).ownerKey)

    @Test fun originalSourceGetsOnlyItsPrivateConfigCookieJarAndBoundedScriptContext() = runBlocking<Unit> {
        lease().use { owner ->
            val context = KotatsuLoaderContext(owner, source, bundle, "Fixture UA", true)
            try {
                assertSame(context.httpClient.cookieJar, context.cookieJar)
                assertEquals("first.example", context.getConfig(source)[ConfigKey.Domain("first.example")])
                assertTrue(runCatching { context.getConfig(other) }.isFailure)
                assertEquals(listOf(source), context.parsers.sources); assertNull(context.parsers.findSource(other.name))
                assertTrue(runCatching { context.newParserInstance(other) }.isFailure)
                assertNull(context.resolveLink("https://books.example/shared-title"))
                val raw = byteArrayOf(0, 1, 2, -1)
                assertArrayEquals(raw, context.decodeBase64(context.encodeBase64(raw)))
                assertEquals("https://books.example/chapter?x=1|Fixture UA",
                    context.evaluateJs("https://books.example/chapter?x=1", "location.href + '|' + navigator.userAgent", 2000))
                assertTrue(runCatching { context.evaluateJs("http://127.0.0.1/private", "42", 2000) }.isFailure)
                val interaction = runCatching { context.captureWebViewUrls("https://books.example/private?token=fixture", Regex("image"), 2000) }
                    .exceptionOrNull()
                assertTrue(interaction is KotatsuBrowserRequired)
                assertFalse(interaction.toString().contains("token=fixture"))
            } finally { context.closeAndJoin() }
        }
    }

    @Test fun retainedSettingsAndClientsCannotSurviveContextCloseConfigurationOrProfileChange() = runBlocking<Unit> {
        lease().use { owner ->
            val context = KotatsuLoaderContext(owner, source, bundle, "Fixture UA", true)
            val config = context.getConfig(source)
            context.closeAndJoin()
            assertTrue(runCatching { config[ConfigKey.Domain("first.example")] }.isFailure)
            assertTrue(runCatching { context.httpClient }.isFailure)
        }
        lease().use { owner ->
            val context = KotatsuLoaderContext(owner, source, bundle, "Fixture UA", true)
            try {
                storage.open(profile, KotatsuSourceMetadata(source).ownerKey, NativePreferencePurpose.USER_SETTINGS).use { writer ->
                    assertTrue(writer.getSharedPreferences(KotatsuSourceConfig.namespace(source.name), 0).edit()
                        .putString("domain", "changed.example").commit())
                }
                assertTrue(runCatching { context.requireCurrent() }.isFailure)
                profile = "another-profile"
                assertTrue(runCatching { context.getDefaultUserAgent() }.isFailure)
            } finally { context.closeAndJoin() }
        }
        storage.open(profile, "f".repeat(64)).use { wrong ->
            assertTrue(runCatching { KotatsuLoaderContext(wrong, source, bundle, "Fixture UA", true) }.isFailure)
        }
    }
}
