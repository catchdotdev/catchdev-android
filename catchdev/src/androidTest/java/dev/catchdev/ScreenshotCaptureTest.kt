package dev.catchdev

import android.app.Activity
import android.app.Dialog
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.PopupWindow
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
import org.junit.Assert.assertFalse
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
        ScreenshotCapturer.lastCaptureWindowsOver = 0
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
     * A dialog is a window of its own, over the activity's. A page shown as a dialog (a login
     * sheet, a search page, a bottom sheet) is what the person was looking at, and until 0.2.4 the
     * screenshot showed the page under it instead. On API 24 to 28 the windows are found another
     * way than from 29 (see AppWindows), and this runs on both.
     */
    @Test
    fun aDialogOverTheScreenIsInTheScreenshot() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            lateinit var dialog: Dialog
            scenario.onActivity { host ->
                dialog = Dialog(host).apply {
                    requestWindowFeature(Window.FEATURE_NO_TITLE)
                    setContentView(solid(host, DIALOG_COLOR, host.window.decorView.width / 2))
                    show()
                }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync() // the dialog has drawn
            try {
                CatchDev.presentReporter()
                waitForTag("catchdev.reporter.attachment.0")

                assertEquals("windows over the screen in the screenshot", 1, ScreenshotCapturer.lastCaptureWindowsOver)
                val (middle, edge) = middleAndLeftEdgeOfTheScreenshot()
                assertTrue(
                    "middle pixel #${Integer.toHexString(middle)} should be the dialog's #${Integer.toHexString(DIALOG_COLOR)}",
                    sameColour(middle, DIALOG_COLOR),
                )
                // Beside the dialog the screen shows through the dimming a dialog asks for: the
                // host's colour, darker, as the person saw it.
                assertFalse("the screen beside the dialog is dimmed", sameColour(edge, CaptureHostActivity.HOST_COLOR))
                assertTrue(
                    "edge pixel #${Integer.toHexString(edge)} should be the host's colour, dimmed",
                    Color.green(edge) > Color.red(edge) && Color.green(edge) > Color.blue(edge) &&
                        Color.green(edge) < Color.green(CaptureHostActivity.HOST_COLOR),
                )
                tag("catchdev.reporter.cancel").perform(click())
            } finally {
                scenario.onActivity { dialog.dismiss() }
            }
        }
    }

    /**
     * A dialog the screen shows as it is created (a consent dialog; any dialog fragment after a
     * rotation) is added before the activity's own window, which Android adds after `onResume`.
     * It is in the screenshot all the same.
     */
    @Test
    fun aDialogShownAsTheScreenIsCreatedIsInTheScreenshot() {
        val intent = Intent(ApplicationProvider.getApplicationContext<Context>(), CaptureHostActivity::class.java)
            .putExtra(CaptureHostActivity.EXTRA_DIALOG_AT_START, false)
        ActivityScenario.launch<CaptureHostActivity>(intent).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            CatchDev.presentReporter()
            waitForTag("catchdev.reporter.attachment.0")

            assertEquals("windows over the screen in the screenshot", 1, ScreenshotCapturer.lastCaptureWindowsOver)
            val (middle, _) = middleAndLeftEdgeOfTheScreenshot()
            assertTrue("middle pixel #${Integer.toHexString(middle)} should be the dialog's", sameColour(middle, DIALOG_COLOR))
            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    /** And when that dialog is secure, nothing is captured. */
    @Test
    fun aSecureDialogShownAsTheScreenIsCreatedMeansNoScreenshot() {
        val intent = Intent(ApplicationProvider.getApplicationContext<Context>(), CaptureHostActivity::class.java)
            .putExtra(CaptureHostActivity.EXTRA_DIALOG_AT_START, true)
        ActivityScenario.launch<CaptureHostActivity>(intent).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            CatchDev.presentReporter()
            waitForTag(MISSING_NOTE)
            tag("catchdev.reporter.attachment.0").check(doesNotExist())
            assertNull("no capture ran", ScreenshotCapturer.lastCaptureMethod)
            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    /** A menu or another pop-up is a window too, with no dimming: the screen beside it is as it was. */
    @Test
    fun aPopupOverTheScreenIsInTheScreenshot() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            lateinit var popup: PopupWindow
            scenario.onActivity { host ->
                val side = host.window.decorView.width / 2
                popup = PopupWindow(solid(host, DIALOG_COLOR, side), side, side)
                popup.showAtLocation(host.window.decorView, Gravity.CENTER, 0, 0)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            try {
                CatchDev.presentReporter()
                waitForTag("catchdev.reporter.attachment.0")

                assertEquals("windows over the screen in the screenshot", 1, ScreenshotCapturer.lastCaptureWindowsOver)
                val (middle, edge) = middleAndLeftEdgeOfTheScreenshot()
                assertTrue("middle pixel #${Integer.toHexString(middle)} should be the pop-up's", sameColour(middle, DIALOG_COLOR))
                assertTrue("edge pixel #${Integer.toHexString(edge)} should be the host's", sameColour(edge, CaptureHostActivity.HOST_COLOR))
                tag("catchdev.reporter.cancel").perform(click())
            } finally {
                scenario.onActivity { popup.dismiss() }
            }
        }
    }

    /**
     * A dialog the host marked secure (a PIN, a card number) over a screen that isn't: nothing is
     * captured, not the dialog and not the screen under it, and the reporter says so.
     */
    @Test
    fun aSecureDialogOverTheScreenIsNotCapturedAndNeitherIsTheScreen() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            lateinit var dialog: Dialog
            scenario.onActivity { host ->
                dialog = Dialog(host).apply {
                    requestWindowFeature(Window.FEATURE_NO_TITLE)
                    window!!.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    setContentView(solid(host, DIALOG_COLOR, host.window.decorView.width / 2))
                    show()
                }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            try {
                CatchDev.presentReporter()
                waitForTag(MISSING_NOTE)
                tag("catchdev.reporter.attachment.0").check(doesNotExist())
                assertNull("no capture ran", ScreenshotCapturer.lastCaptureMethod)
                tag("catchdev.reporter.cancel").perform(click())
            } finally {
                scenario.onActivity { dialog.dismiss() }
            }
        }
    }

    /**
     * A secure window that would not be drawn is a reason for no screenshot all the same. This one
     * is invisible (its alpha is zero), so it is not among the windows drawn over the screen.
     */
    @Test
    fun aSecureWindowThatWouldNotBeDrawnStillMeansNoScreenshot() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            lateinit var dialog: Dialog
            scenario.onActivity { host ->
                dialog = Dialog(host).apply {
                    requestWindowFeature(Window.FEATURE_NO_TITLE)
                    window!!.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    window!!.attributes = window!!.attributes.apply { alpha = 0f }
                    setContentView(solid(host, DIALOG_COLOR, host.window.decorView.width / 2))
                    show()
                }
                assertEquals("precondition: not a window that is drawn", 0, AppWindows.over(host.window.decorView).size)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            try {
                scenario.onActivity { host ->
                    assertEquals("precondition: not a window that is drawn", 0, AppWindows.over(host.window.decorView).size)
                }
                CatchDev.presentReporter()
                waitForTag(MISSING_NOTE)
                tag("catchdev.reporter.attachment.0").check(doesNotExist())
                assertNull("no capture ran", ScreenshotCapturer.lastCaptureMethod)
                tag("catchdev.reporter.cancel").perform(click())
            } finally {
                scenario.onActivity { dialog.dismiss() }
            }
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

    /** A square of one colour, [side] pixels each way. */
    private fun solid(context: Context, colour: Int, side: Int) =
        View(context).apply {
            setBackgroundColor(colour)
            minimumWidth = side
            minimumHeight = side
        }

    /** The screenshot's middle pixel, and one at its left edge, halfway down. */
    private fun middleAndLeftEdgeOfTheScreenshot(): Pair<Int, Int> {
        var pixels = 0 to 0
        tag("catchdev.reporter.attachment.0").check { view, notFound ->
            if (view == null) throw notFound
            val image = (view as ViewGroup).getChildAt(0) as ImageView
            val bitmap = (image.drawable as BitmapDrawable).bitmap
            pixels = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2) to bitmap.getPixel(bitmap.width / 50, bitmap.height / 2)
        }
        return pixels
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

        const val DIALOG_COLOR = CaptureHostActivity.DIALOG_COLOR
    }
}
