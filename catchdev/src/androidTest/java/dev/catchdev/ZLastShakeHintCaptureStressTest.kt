package dev.catchdev

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * The reporter can be asked for at any moment of the hint's life: as it slides in, while it is
 * there, as it slides out, just as it has gone. And the app can be doing anything meanwhile:
 * drawing quickly, drawing slowly, keeping its main thread busy for longer than the reporter
 * waits, or holding its window's drawing back. In none of it is the hint in the picture.
 *
 * The picture is taken as `presentReporter` takes it: once the hint says it is gone.
 *
 * In a class of its own, named to come last among the library's device tests: it keeps the
 * device busy for most of a minute, opening and closing a screen for every picture with the
 * launcher drawn in between. Once, on a slow emulator in CI, the four tests that ran after it
 * (it was then in the middle of [ShakeHintOnDeviceTest]) found another window holding the focus.
 * It sends no tap and no key, so nothing it keeps the main thread from is waiting for an answer.
 */
@RunWith(AndroidJUnit4::class)
class ZLastShakeHintCaptureStressTest {
    @get:Rule
    val whatHadTheFocus = WhatHadTheFocus()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/api/v1/feedback/config") {
                    MockResponse().setBody("""{"shakeHint":{"enabled":true}}""")
                } else {
                    MockResponse().setResponseCode(404)
                }
        }
        server.start()
    }

    @After
    fun tearDown() {
        CatchDev.stopForTesting()
        ShakeHintStore.file(context).delete()
        CatchDev.shakeHint.visibleMs = ShakeHint.VISIBLE_MS
        runCatching { server.shutdown() }
    }

    @Test
    fun noPictureTakenAtAnyMomentOfTheHintsLifeHasTheHintInIt() {
        CatchDev.shakeHint.visibleMs = 300 // slides in until 940 ms, there until 1,240, slides out until 1,740
        val withTheHint = mutableListOf<String>()
        for (app in listOf("quick", "slow", "busy for 505 ms", "busy for 900 ms", "holds its drawing back")) {
            for (moment in listOf(0L, 470, 1_100, 1_500, 1_750)) {
                startAsOnAFirstLaunch()
                ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
                    val hint = awaitHint(scenario)
                    val taken = AtomicReference<Bitmap?>()
                    val done = CountDownLatch(1)
                    var row = Rect()
                    var window = Rect()
                    SystemClock.sleep(moment)
                    scenario.onActivity { activity ->
                        val decor = activity.window.decorView
                        val bottom = decor.height - (hint.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
                        // The whole row the hint moves along, wherever in it the hint was: the pill, the
                        // phone above it and the shadows, 84 dp high.
                        row = Rect(0, bottom - (84 * activity.resources.displayMetrics.density).toInt(), decor.width, bottom)
                        window = Rect(0, 0, decor.width, decor.height)
                        if (app == "slow") drawSlowly(activity, frames = 30, eachMs = 35)
                        CatchDev.shakeHint.whenGone {
                            ScreenshotCapturer.capture(activity) { bitmap ->
                                taken.set(bitmap)
                                done.countDown()
                            }
                        }
                        if (app == "holds its drawing back") holdDrawingBack(activity, forMs = 1_000)
                        if (app.startsWith("busy")) SystemClock.sleep(if ("505" in app) 505 else 900)
                    }
                    assertTrue("the capture ended ($app, $moment ms)", done.await(20, TimeUnit.SECONDS))
                    val bitmap = checkNotNull(taken.get()) { "no picture ($app, $moment ms)" }
                    val wrong = wrongColumns(bitmap, row, window)
                    if (wrong > 0) withTheHint += "$app, $moment ms (${ScreenshotCapturer.lastCaptureMethod}): $wrong of 79 columns"
                    // What this round set going (slow frames, drawing held back) is over before the
                    // screen closes: a screen is not closed while its main thread is kept busy.
                    SystemClock.sleep(if (app == "quick") 0 else 1_200)
                }
            }
        }
        assertEquals("pictures with the hint in them", emptyList<String>(), withTheHint)

        // And the check can see a hint: the same look at a picture taken with the hint in place.
        CatchDev.shakeHint.visibleMs = 120_000
        startAsOnAFirstLaunch()
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            val hint = awaitHint(scenario)
            SystemClock.sleep(1_500) // slid in, and drawn there
            val taken = AtomicReference<Bitmap?>()
            val done = CountDownLatch(1)
            var row = Rect()
            var window = Rect()
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                row = Rect(0, hint.top, decor.width, hint.bottom)
                window = Rect(0, 0, decor.width, decor.height)
                ScreenshotCapturer.capture(activity) { bitmap ->
                    taken.set(bitmap)
                    done.countDown()
                }
            }
            assertTrue(done.await(20, TimeUnit.SECONDS))
            val wrong = wrongColumns(checkNotNull(taken.get()), row, window)
            assertTrue("a picture with the hint in place shows it ($wrong of 79 columns)", wrong > 0)
        }
    }

    /** A new process on a device that has never shown the hint: nothing kept, the options as they come. */
    private fun startAsOnAFirstLaunch() {
        CatchDev.stopForTesting()
        ShakeHintStore.file(context).delete()
        CatchDev.isDebugLoggingEnabled = true // adb logcat -s CatchDev
        CatchDev.start(context, "hint-stress-key", server.url("/").toString())
        CatchDev.clearOutboxForTesting()
    }

    private fun awaitHint(scenario: ActivityScenario<CaptureHostActivity>): View {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < deadline) {
            var hint: View? = null
            scenario.onActivity { activity -> hint = activity.window.decorView.findViewById(R.id.catchdev_shake_hint) }
            hint?.let { return it }
            SystemClock.sleep(50)
        }
        throw AssertionError("no hint came up")
    }

    /** How many of 79 columns across [row] of a picture of [window] are not the screen's colour. */
    private fun wrongColumns(bitmap: Bitmap, row: Rect, window: Rect): Int = (1..79).count { x ->
        listOf(0.3f, 0.5f, 0.7f).any { dy ->
            val px = (row.left + row.width() * (x / 80f)) / window.width() * bitmap.width
            val py = (row.top + row.height() * dy) / window.height() * bitmap.height
            val pixel = bitmap.getPixel(px.toInt().coerceIn(0, bitmap.width - 1), py.toInt().coerceIn(0, bitmap.height - 1))
            !sameColour(pixel, CaptureHostActivity.HOST_COLOR)
        }
    }

    private fun sameColour(a: Int, b: Int, tolerance: Int = 3) =
        abs(Color.red(a) - Color.red(b)) <= tolerance &&
            abs(Color.green(a) - Color.green(b)) <= tolerance &&
            abs(Color.blue(a) - Color.blue(b)) <= tolerance

    /** Main thread: the app's window is not drawn for [forMs], as while a splash screen is kept up. */
    private fun holdDrawingBack(activity: Activity, forMs: Long) {
        val decor = activity.window.decorView
        val until = SystemClock.uptimeMillis() + forMs
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (SystemClock.uptimeMillis() < until) return false
                decor.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
    }

    /** Main thread: the next [frames] frames each take [eachMs] of the main thread, and redraw the screen. */
    private fun drawSlowly(activity: Activity, frames: Int, eachMs: Long) {
        var left = frames
        val choreographer = Choreographer.getInstance()
        val content = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        choreographer.postFrameCallback(object : Choreographer.FrameCallback {
            override fun doFrame(at: Long) {
                SystemClock.sleep(eachMs)
                content.invalidate()
                if (--left > 0) choreographer.postFrameCallback(this)
            }
        })
    }
}
