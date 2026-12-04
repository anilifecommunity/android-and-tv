package cc.anilife.runtime

import android.app.Application
import android.util.Log as AndroidLog
import com.lagradost.api.Log
import com.lagradost.cloudstream3.mvvm.logError
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class RuntimeLogSinkTest {
    @Before fun setup() { RuntimeLogSink.sink = null; ShadowLog.clear() }
    @After fun cleanup() { RuntimeLogSink.sink = null }

    @Test fun `SDK payloads and exception messages are silent until the host supplies a sink`() {
        val bytes = ByteArrayOutputStream()
        val previous = System.err
        try {
            System.setErr(PrintStream(bytes))
            Log.d("Provider", "fixture-private-token")
            Log.e("Provider", "https://cdn.invalid/video?token=fixture-private-token")
            logError(IllegalStateException("fixture-private-token"))
        } finally { System.setErr(previous) }
        assertFalse(bytes.toString(Charsets.UTF_8.name()).contains("fixture-private-token"))
        assertFalse(ShadowLog.getLogs().any { it.msg.contains("fixture-private-token") })
    }

    @Test fun `host policy receives diagnostics through one controlled sink`() {
        val messages = mutableListOf<Triple<Int, String, String>>()
        RuntimeLogSink.sink = { priority, tag, message -> messages += Triple(priority, tag, message) }
        Log.i("Provider", "fixture")
        assertEquals(listOf(Triple(AndroidLog.INFO, "Provider", "fixture")), messages)
        assertFalse(ShadowLog.getLogs().any { it.tag == "Provider" })
    }

    @Test fun `a failing diagnostic sink cannot break resolution`() {
        RuntimeLogSink.sink = { _, _, _ -> throw IllegalStateException("fixture logger failure") }
        Log.e("Provider", "fixture")
    }
}
