package cc.anilife.runtime

import android.app.Application
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.DataStore
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.extractorApis
import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class PluginBinaryCompatibilityTest {
    @Test
    fun packagedPluginLinksSettingsAndExtractorCallbacks() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefix = "cc.anilife.runtime.fixture.CompatibilityFixturePlugin"
        val archive = File.createTempFile("compatibility-", ".cs3", context.cacheDir)
        try {
            JarOutputStream(archive.outputStream()).use { jar ->
                for (name in listOf(prefix, "$prefix\$Provider", "$prefix\$Extractor", "$prefix\$Extractor\$getUrl\$1")) {
                    val path = name.replace('.', '/') + ".class"
                    jar.putNextEntry(JarEntry(path))
                    javaClass.classLoader!!.getResourceAsStream(path)!!.use { it.copyTo(jar) }
                    jar.closeEntry()
                }
                jar.putNextEntry(JarEntry("manifest.json"))
                jar.write("""{"name":"Compatibility fixture","pluginClassName":"$prefix","version":1,"requiresResources":false}""".toByteArray())
                jar.closeEntry()
            }
            val manifest = JarFile(archive).use { jar ->
                jar.getInputStream(jar.getJarEntry("manifest.json")).use {
                    DataStore.mapper.readValue(it, BasePlugin.Manifest::class.java)
                }
            }
            val loader = object : URLClassLoader(arrayOf(archive.toURI().toURL()), Plugin::class.java.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (!name.startsWith(prefix)) return super.loadClass(name, resolve)
                    return (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
                }
            }
            loader.use {
                val plugin = it.loadClass(manifest.pluginClassName).getDeclaredConstructor().newInstance() as Plugin
                assertSame(loader, plugin.javaClass.classLoader)
                plugin.filename = archive.path
                try {
                    plugin.load(context)
                    assertEquals("initial", context.getKey("fixture", "server", String::class.java))
                    plugin.openSettings!!.invoke(context)
                    // Inlined legacy readers and newer Context extensions share the same JSON bytes.
                    val raw = DataStore.getSharedPrefs(context).getString("fixture/server", null)
                    assertEquals("selected", DataStore.mapper.readValue(raw, String::class.java))
                    assertEquals("selected", DataStore.getKey("fixture/server", String::class.java))
                    assertEquals(1, APIHolder.allProviders.count { provider -> provider.sourcePlugin == archive.path })
                    val extractor = extractorApis.single { extractor -> extractor.sourcePlugin == archive.path }
                    val links = extractor.getUrl("https://example.invalid/embed", null)!!
                    assertEquals("https://example.invalid/master.m3u8", links.single().url)
                    assertEquals(ExtractorLinkType.M3U8, links.single().type)
                    val callbacks = mutableListOf<String>()
                    extractor.getUrl("https://example.invalid/embed", null, {}, { link -> callbacks.add(link.url) })
                    assertEquals(listOf(links.single().url), callbacks)
                } finally {
                    plugin.beforeUnload()
                    APIHolder.allProviders.removeAll { provider -> provider.sourcePlugin == archive.path }
                    extractorApis.removeAll { extractor -> extractor.sourcePlugin == archive.path }
                    DataStore.getSharedPrefs(context).edit().clear().commit()
                }
            }
        } finally {
            archive.delete()
        }
    }
}
