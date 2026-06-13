package dev.catchdev

import android.app.Activity
import android.view.WindowManager
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenshotCapturerTest {

    /**
     * FLAG_SECURE marks a screen as sensitive (passwords, payments). An in-process
     * PixelCopy is NOT blocked by the flag, so the capturer must skip it explicitly —
     * the docs promise secure screens are never captured.
     */
    @Test
    fun flagSecureWindowIsSkipped() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        var invoked = false
        ScreenshotCapturer.capture(activity) { bitmap ->
            invoked = true
            assertNull("FLAG_SECURE screen must not be captured", bitmap)
        }
        assertTrue("callback must fire synchronously for the secure-skip path", invoked)
    }
}
