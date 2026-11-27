package dev.catchdev

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.view.ViewGroup
import android.widget.ImageView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.CoreMatchers.equalTo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Real screenshot capture, end to end, through the public entry point: a host screen is up,
 * `CatchDev.presentReporter()` captures it, and the reporter opens with that screenshot attached.
 *
 * Runs on every API level the SDK supports. On API 24–25 the capture must take the View.draw
 * fallback — `PixelCopy.request(Window, …)` doesn't exist there, and calling it crashed the host
 * app — and on API 26+ it must use PixelCopy. The test asserts the path the capture actually
 * took ([ScreenshotCapturer.lastCaptureMethod]), not the one it was supposed to take, and that the
 * pixels are the host's screen rather than a blank bitmap.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotCaptureTest {
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Nothing is sent: the reporter is closed before Send.
        CatchDev.start(context, "test-key", "http://127.0.0.1:1")
        CatchDev.clearOutboxForTesting()
        CatchDev.isDebugLoggingEnabled = true // logs the capture path: adb logcat -s CatchDev
        ScreenshotCapturer.lastCaptureMethod = null
    }

    @After
    fun tearDown() {
        CatchDev.isDebugLoggingEnabled = false
    }

    @Test
    fun presentReporterCapturesTheHostScreenAndAttachesIt() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync() // the host has drawn

            CatchDev.presentReporter()

            // The reporter opened with an attachment — a screenshot: only screenshots get the pencil.
            waitForTag("catchdev.reporter.attachment.0")
            tag("catchdev.reporter.attachment.edit.0").perform(scrollTo()).check(matches(isDisplayed()))

            val expected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ScreenshotCapturer.Method.PIXEL_COPY
            } else {
                ScreenshotCapturer.Method.DRAW_VIEW
            }
            assertEquals(
                "the path the capture actually took on API ${Build.VERSION.SDK_INT}",
                expected,
                ScreenshotCapturer.lastCaptureMethod,
            )

            // The attached bitmap is the host's screen, not a blank one: its middle is the host colour.
            tag("catchdev.reporter.attachment.0").check { view, notFound ->
                if (view == null) throw notFound
                val image = (view as ViewGroup).getChildAt(0) as ImageView
                val bitmap = (image.drawable as BitmapDrawable).bitmap
                val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                assertTrue(
                    "middle pixel #${Integer.toHexString(pixel)} should be the host colour #${Integer.toHexString(CaptureHostActivity.HOST_COLOR)}",
                    sameColour(pixel, CaptureHostActivity.HOST_COLOR),
                )
            }

            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    private fun sameColour(a: Int, b: Int, tolerance: Int = 3) =
        abs(Color.red(a) - Color.red(b)) <= tolerance &&
            abs(Color.green(a) - Color.green(b)) <= tolerance &&
            abs(Color.blue(a) - Color.blue(b)) <= tolerance

    private fun tag(value: String) = onView(withTagValue(equalTo(value as Any)))

    /** Waits for the view to exist and be visible (it may sit below the fold). */
    private fun waitForTag(value: String, timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                tag(value).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
                return
            } catch (_: Throwable) {
                Thread.sleep(100)
            }
        }
        tag(value).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
    }
}
