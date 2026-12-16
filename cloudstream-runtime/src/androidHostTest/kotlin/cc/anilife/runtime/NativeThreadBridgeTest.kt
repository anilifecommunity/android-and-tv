package cc.anilife.runtime

import android.app.Application
import android.os.Looper
import com.lagradost.cloudstream3.utils.runOnMainThreadNative
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeThreadBridgeTest {
    @Test fun `main caller executes inline without a newer Looper API`() {
        var called = false
        runOnMainThreadNative { called = true }
        assertTrue(called)
    }

    @Test fun `worker caller posts exactly once to the main looper`() {
        var calls = 0
        var callbackLooper: Looper? = null
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                runOnMainThreadNative { calls++; callbackLooper = Looper.myLooper() }
            } catch (error: Throwable) { failure.set(error) }
        }
        worker.start(); worker.join(5_000)
        assertFalse("worker did not finish", worker.isAlive)
        assertNull(failure.get())
        assertEquals(0, calls)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, calls)
        assertEquals(Looper.getMainLooper(), callbackLooper)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, calls)
    }
}
