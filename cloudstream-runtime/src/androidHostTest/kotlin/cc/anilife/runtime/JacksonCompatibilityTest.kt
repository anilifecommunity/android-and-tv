package cc.anilife.runtime

import android.app.Application
import com.fasterxml.jackson.core.exc.StreamConstraintsException
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.DataStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class JacksonCompatibilityTest {
    data class Settings(val server: String, val languages: List<String>, val retries: Int = 2)

    @Test fun compiledPluginsRetainTheLegacyKotlinModuleConstructor() {
        assertEquals("2.18.12", mapper.version().toString())
        assertEquals("2.18.12", mapper.factory.version().toString())
        val constructor = KotlinModule::class.java.getConstructor(
            Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
        )
        assertTrue(constructor.newInstance(512, false, false) is KotlinModule)
    }

    @Test fun kotlinDefaultsAndCollectionsRoundTripThroughBothMappers() {
        for (json in listOf(mapper, DataStore.mapper)) {
            val expected = Settings("selected", listOf("en", "日本語"))
            val decoded = json.readValue("""{"server":"selected","languages":["en","日本語"]}""", Settings::class.java)
            assertEquals(expected, decoded)
            assertEquals(expected, json.readValue(json.writeValueAsString(decoded), Settings::class.java))
        }
    }

    @Test fun untrustedJsonCannotSelectItsOwnJvmClass() {
        val value = mapper.readValue("""{"@class":"java.lang.Runtime","value":"plain data"}""", Map::class.java)
        assertEquals("java.lang.Runtime", value["@class"])
        assertEquals("plain data", value["value"])
    }

    @Test fun deeplyNestedInputStopsAtTheParserLimit() {
        val depth = mapper.factory.streamReadConstraints().maxNestingDepth + 1
        assertTrue(depth in 2..10_000)
        val input = "[".repeat(depth) + "0" + "]".repeat(depth)
        assertThrows(StreamConstraintsException::class.java) { mapper.readTree(input) }
    }
}
