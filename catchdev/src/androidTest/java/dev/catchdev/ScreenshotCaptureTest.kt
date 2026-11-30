package dev.catchdev

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ImageView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.CoreMatchers.equalTo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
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
        CatchDev.isScreenshotAttachmentEnabled = true
    }

    @Test
    fun presentReporterCapturesTheHostScreenAndAttachesIt() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync() // the host has drawn

            CatchDev.presentReporter()

            // The reporter opened with an attachment — a screenshot: only screenshots get the pencil.
            waitForTag("catchdev.reporter.attachment.0")
            tag("catchdev.reporter.attachment.edit.0").perform(scrollTo()).check(matches(isDisplayed()))
            tag(MISSING_NOTE).check(doesNotExist())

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

    /**
     * `isScreenshotAttachmentEnabled = false`, for an app that never wants its screens captured:
     * the same host screen, the same call, and the reporter opens with nothing attached because
     * nothing was captured. The Screenshot tool has nothing to open either.
     */
    @Test
    fun withScreenshotsTurnedOffNothingIsCapturedOrAttached() {
        CatchDev.isScreenshotAttachmentEnabled = false
        ActivityScenario.launch(CaptureHostActivity::class.java).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync() // the host has drawn

            CatchDev.presentReporter()

            waitForTag("catchdev.reporter.message")
            tag("catchdev.reporter.attachment.0").check(doesNotExist())
            assertNull("no capture ran", ScreenshotCapturer.lastCaptureMethod)
            tag(MISSING_NOTE).check(doesNotExist()) // none was expected, so nothing is missing

            tag("catchdev.reporter.tool.screenshot").perform(scrollTo(), click())
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            tag("catchdev.annotate.done").check(doesNotExist())
            tag("catchdev.reporter.attachment.0").check(doesNotExist())

            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    /**
     * A screen the host marked `FLAG_SECURE` (a password, a card number) is never captured: the
     * reporter opens from it with nothing attached. Nothing else would stop the capture on a
     * device: the flag blocks other apps' screenshots, not an app's copy of its own window.
     */
    @Test
    fun aScreenTheHostMarkedSecureIsNotCaptured() {
        val secureScreen = Intent(ApplicationProvider.getApplicationContext(), CaptureHostActivity::class.java)
            .putExtra(CaptureHostActivity.EXTRA_SECURE, true)
        ActivityScenario.launch<CaptureHostActivity>(secureScreen).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync() // the host has drawn

            CatchDev.presentReporter()

            waitForTag("catchdev.reporter.message")
            tag("catchdev.reporter.attachment.0").check(doesNotExist())
            assertNull("no capture ran", ScreenshotCapturer.lastCaptureMethod)
            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    /**
     * When the screen couldn't be captured, the reporter says so where the screenshot would be,
     * so the person knows the report goes without one. A secure screen is the capture a test can
     * make come back empty on any device: the SDK never captures one.
     */
    @Test
    fun aScreenThatCouldNotBeCapturedIsSaidSoInTheReporter() {
        val secureScreen = Intent(ApplicationProvider.getApplicationContext(), CaptureHostActivity::class.java)
            .putExtra(CaptureHostActivity.EXTRA_SECURE, true)
        ActivityScenario.launch<CaptureHostActivity>(secureScreen).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync() // the host has drawn

            CatchDev.presentReporter()

            waitForTag(MISSING_NOTE)
            tag(MISSING_NOTE).perform(scrollTo())
                .check(matches(isDisplayed()))
                .check(matches(withText("The screen couldn’t be captured, so no screenshot is attached.")))
            tag("catchdev.reporter.attachment.0").check(doesNotExist())
            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    /**
     * One reporter at a time. A second shake, or a second tap on the host's own button, while
     * the reporter is opening or open does nothing; once it is closed, the next one opens.
     */
    @Test
    fun aSecondRequestWhileTheReporterIsOpenDoesNotOpenAnother() {
        countingReportersOpened { opened ->
            ActivityScenario.launch(CaptureHostActivity::class.java).use {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()

                CatchDev.presentReporter()
                CatchDev.presentReporter() // straight after, before the first has opened
                waitForTag("catchdev.reporter.message")
                CatchDev.presentReporter() // and again once it is open
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals("reporters opened", 1, opened.get())

                tag("catchdev.reporter.cancel").perform(click())
                // Closing is not instant, and a request made before it is done is ignored too.
                val deadline = System.currentTimeMillis() + 10_000
                while (opened.get() < 2 && System.currentTimeMillis() < deadline) {
                    CatchDev.presentReporter()
                    Thread.sleep(100)
                }
                waitForTag("catchdev.reporter.message")
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals("after the first was closed, one more", 2, opened.get())
                tag("catchdev.reporter.cancel").perform(click())
            }
        }
    }

    /** `presentReporter()` in an app that never called `start` opens nothing, and breaks nothing. */
    @Test
    fun beforeTheSdkIsStartedARequestForTheReporterIsIgnored() {
        CatchDev.stopForTesting()
        countingReportersOpened { opened ->
            ActivityScenario.launch(CaptureHostActivity::class.java).use {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()

                CatchDev.presentReporter()

                // A reporter would be on its way by now, behind a capture that takes a moment.
                // There is nothing to wait for when none is coming, so watch for a while.
                val watchUntil = System.currentTimeMillis() + 3_000
                while (opened.get() == 0 && System.currentTimeMillis() < watchUntil) Thread.sleep(100)
                assertEquals("reporters opened", 0, opened.get())
                assertNull("nothing was captured either", ScreenshotCapturer.lastCaptureMethod)
                tag("catchdev.reporter.message").check(doesNotExist())
            }
        }
    }

    /** Runs [block] with a count of the reporter screens created while it runs. */
    private fun countingReportersOpened(block: (AtomicInteger) -> Unit) {
        val opened = AtomicInteger()
        val counter = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is ReporterActivity) opened.incrementAndGet()
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        val application = ApplicationProvider.getApplicationContext<Application>()
        application.registerActivityLifecycleCallbacks(counter)
        try {
            block(opened)
        } finally {
            application.unregisterActivityLifecycleCallbacks(counter)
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

    private companion object {
        /** The reporter's note that the report has no screenshot. */
        const val MISSING_NOTE = "catchdev.reporter.screenshot.missing"
    }
}
