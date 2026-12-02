package cc.anilife.runtime

import android.app.Application
import com.lagradost.cloudstream3.getRhinoContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.javascript.Context
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class RhinoCompatibilityTest {
    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun legacyContextEvaluatesExtractorJavaScriptWithoutJvmCodeGeneration() = runBlocking {
        val context = getRhinoContext()
        try {
            assertTrue(context.isInterpretedMode)
            val scope = context.initSafeStandardObjects()
            val script = """JSON.parse('{"parts":["https:","","example.invalid","video.m3u8"]}').parts.join('/')"""
            assertEquals("https://example.invalid/video.m3u8", Context.toString(
                context.evaluateString(scope, script, "extractor-fixture", 1, null),
            ))
        } finally {
            Context.exit()
        }
    }
}
