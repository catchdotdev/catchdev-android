package dev.catchdev

import android.os.Looper
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CatchDev.traceparent] in an app's own unit tests. They run on the plain JVM, against the
 * android.jar that the Android Gradle plugin makes for them, in which every method of Android's
 * throws. The README adds the header in an OkHttp interceptor, which the tests of an app's
 * repositories run: so loading [CatchDev] must call nothing of Android's.
 *
 * Not run with Robolectric, which stands in for Android: this is the app's JVM, not a phone's.
 */
class TraceparentWithoutAndroidTest {
    @Test
    fun traceparentWorksInAnAppsUnitTests() {
        // What this test stands on: Android's methods throw here, as in an app's unit tests.
        val notMocked = assertThrows(RuntimeException::class.java) { Looper.getMainLooper() }
        assertTrue(notMocked.message, notMocked.message.orEmpty().contains("not mocked"))

        // Twice: once the object failed to load, every later call failed too, with another error.
        repeat(2) {
            val sampled = CatchDev.traceparent()
            assertTrue(sampled, Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-01").matches(sampled))
            val unsampled = CatchDev.traceparent(sampled = false)
            assertTrue(unsampled, Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-00").matches(unsampled))
        }
    }
}
