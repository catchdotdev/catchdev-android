package dev.catchdev

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Screenshot capture on every supported API level. Robolectric runs these against the real
 * framework jar of each `@Config(sdk = …)` level, so the API 24/25 tests run where
 * `PixelCopy.request(Window, …)` genuinely does not exist (it was added in API 26).
 */
@RunWith(RobolectricTestRunner::class)
class ScreenshotCapturerTest {

    @Test
    @Config(sdk = [34])
    fun androidSevenDrawsTheViewsAndAndroidEightOnwardUsesPixelCopy() {
        for (sdk in listOf(24, 25)) {
            assertEquals("API $sdk", ScreenshotCapturer.Method.DRAW_VIEW, ScreenshotCapturer.methodFor(sdk))
        }
        for (sdk in listOf(26, 30, 34, 35)) {
            assertEquals("API $sdk", ScreenshotCapturer.Method.PIXEL_COPY, ScreenshotCapturer.methodFor(sdk))
        }
    }

    /**
     * FLAG_SECURE marks a screen as sensitive (passwords, payments). An in-process
     * PixelCopy is NOT blocked by the flag, so the capturer must skip it explicitly —
     * the docs promise secure screens are never captured.
     */
    @Test
    @Config(sdk = [34])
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

    /** On Android 7.0/7.1 the real entry point takes the fallback, and it yields a screenshot. */
    @Test
    @Config(sdk = [24, 25])
    fun onAndroidSevenTheRootViewIsDrawnIntoABitmap() {
        val activity = laidOutActivity()
        val decor = activity.window.decorView

        val results = captured { ScreenshotCapturer.capture(activity, it) }

        val bitmap = results.single()
        assertNotNull("a screenshot, not a text-only report", bitmap)
        assertEquals(decor.width, bitmap!!.width)
        assertEquals(decor.height, bitmap.height)
        assertTrue("nothing failed, so nothing is logged", warnings().isEmpty())
    }

    /**
     * The crash this guards against: PixelCopy's Window overload called on API 24 throws
     * NoSuchMethodError — an Error, which a `catch (e: Exception)` lets through to the host.
     * Even forced down that path, capture must log once and fall back to a text-only report.
     */
    @Test
    @Config(sdk = [24])
    fun theAndroidSevenCrashIsCaughtIfPixelCopyIsEverAttempted() {
        val activity = laidOutActivity()

        val results = captured { ScreenshotCapturer.capture(activity, ScreenshotCapturer.Method.PIXEL_COPY, it) }

        assertEquals("exactly one callback, with no screenshot", listOf<Bitmap?>(null), results)
        val logged = warnings()
        assertEquals("logged once", 1, logged.size)
        assertTrue(logged.single().contains("NoSuchMethodError"))
    }

    /** Anything capture throws — here a view whose draw fails — sends the report text-only. */
    @Test
    @Config(sdk = [25])
    fun aViewThatThrowsWhileDrawingSendsTheReportTextOnly() {
        val activity = laidOutActivity()
        val exploding = ExplodingView(activity)
        activity.setContentView(exploding)
        shadowOf(Looper.getMainLooper()).idle() // lay the new view out
        exploding.armed = true

        val results = captured { ScreenshotCapturer.capture(activity, it) }

        assertEquals(listOf<Bitmap?>(null), results)
        assertEquals("logged once", 1, warnings().size)
    }

    // MARK: - Helpers

    private fun laidOutActivity(): Activity {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        assertTrue("the window must be laid out for a capture", decor.width > 0 && decor.height > 0)
        return activity
    }

    /** Every value the capture hands its callback (a list, so a double callback shows up). */
    private fun captured(capture: ((Bitmap?) -> Unit) -> Unit): List<Bitmap?> {
        val results = mutableListOf<Bitmap?>()
        capture { results += it }
        shadowOf(Looper.getMainLooper()).idle()
        return results
    }

    private fun warnings() = ShadowLog.getLogsForTag("CatchDev").filter { it.type == Log.WARN }.map { it.msg }

    /** Draws normally until armed, then throws — so only the capture, not the test setup, fails. */
    private class ExplodingView(context: Context) : View(context) {
        var armed = false

        override fun draw(canvas: Canvas) {
            check(!armed) { "draw failed" }
            super.draw(canvas)
        }
    }
}
