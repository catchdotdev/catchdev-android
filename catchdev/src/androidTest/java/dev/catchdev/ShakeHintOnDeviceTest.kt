package dev.catchdev

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ImageView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hamcrest.CoreMatchers.equalTo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * The "Shake to Report" hint on a device, over a host app's screen: it comes up once the backend
 * has answered with its config, in the corner, clear of the system bars; it goes by itself; a tap
 * opens the reporter; and the screenshot the reporter takes has no hint in it.
 *
 * The backend is a MockWebServer on the device. The host screen is one solid colour
 * ([CaptureHostActivity]), so a pixel tells whether the hint is in a picture of it.
 */
@RunWith(AndroidJUnit4::class)
class ShakeHintOnDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer

    /** What the backend answers a request for the config with. */
    @Volatile
    private var answer: () -> MockResponse = { MockResponse().setBody("""{"shakeHint":{"enabled":true}}""") }
    private val asked = CopyOnWriteArrayList<RecordedRequest>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/api/v1/feedback/config") return MockResponse().setResponseCode(404)
                asked += request
                return answer()
            }
        }
        server.start()
        startAsOnAFirstLaunch()
    }

    @After
    fun tearDown() {
        // As the other tests expect to find things: no hint kept, and the options at their defaults.
        CatchDev.stopForTesting()
        ShakeHintStore.file(context).delete()
        CatchDev.shakeHint.visibleMs = ShakeHint.VISIBLE_MS
        CatchDev.isShakeHintEnabled = true
        CatchDev.shakeHintIntervalDays = 7
        CatchDev.isDebugLoggingEnabled = false
        runCatching { server.shutdown() }
    }

    /** A new process on a device that has never shown the hint: nothing kept, the options as they come. */
    private fun startAsOnAFirstLaunch() {
        CatchDev.stopForTesting()
        ShakeHintStore.file(context).delete()
        start()
    }

    /** A key of this test's own: a config it leaves on the device is no other test's. */
    private fun start() {
        CatchDev.isDebugLoggingEnabled = true // adb logcat -s CatchDev
        CatchDev.start(context, "hint-test-key", server.url("/").toString())
        CatchDev.clearOutboxForTesting()
    }

    @Test
    fun theHintComesUpInTheCornerOnceTheConfigIsServedAndGoesByItself() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            assertNull("no hint as the screen opens", hintIn(scenario))
            val hint = awaitHint(scenario)

            // The config was asked for once, with the key and no more.
            val request = asked.single()
            assertEquals("GET", request.method)
            assertEquals("hint-test-key", request.getHeader("x-access-token"))
            assertEquals(0, request.bodySize)

            // Slid in to its place: the bottom end corner, inside the system bars and the cutout.
            awaitSlidIn(scenario, hint)
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                val at = hint.placeIn(decor)
                val clear = barsAndCutout(decor)
                val margin = 16 * activity.resources.displayMetrics.density
                val rightToLeft = decor.layoutDirection == View.LAYOUT_DIRECTION_RTL
                assertTrue("it is on the screen: $at", at.width() > 0 && at.height() > 0)
                assertTrue("above the navigation bar: $at in ${decor.height} with $clear", at.bottom <= decor.height - clear.bottom)
                assertTrue("below the status bar", at.top >= clear.top)
                assertTrue("inside the side edges", at.left >= clear.left && at.right <= decor.width - clear.right)
                if (rightToLeft) {
                    assertEquals("16 dp from the end edge", clear.left + margin, at.left.toFloat(), 2f)
                } else {
                    assertEquals("16 dp from the end edge", decor.width - clear.right - margin, at.right.toFloat(), 2f)
                }
                assertTrue("in the bottom half", at.top > decor.height / 2)
                assertTrue("a touch target of 48 dp", at.height() >= 48 * activity.resources.displayMetrics.density - 1)
                assertFalse("it did not take the focus", hint.isFocused)
                assertEquals("Shake to Report", hint.contentDescription)
            }

            // The screen under it still takes touches: the hint covers only itself.
            val touched = CountDownLatch(1)
            scenario.onActivity { activity ->
                activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0).setOnClickListener { touched.countDown() }
            }
            onView(withId(android.R.id.content)).perform(click())
            assertTrue("a tap on the screen reached the screen", touched.await(5, TimeUnit.SECONDS))

            // About four seconds, then it goes, and leaves nothing in the window.
            awaitGone(scenario, withinMs = 15_000)
            assertNull(hint.parent)
        }
    }

    @Test
    fun turnedOffInTheDashboardNoHintComesUp() {
        answer = { MockResponse().setBody("""{"shakeHint":{"enabled":false}}""") }
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            awaitTheRequest()
            assertNoHintComesUp(scenario)
        }
    }

    @Test
    fun whenTheConfigCannotBeFetchedNoHintComesUp() {
        answer = { MockResponse().setResponseCode(500) }
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            awaitTheRequest()
            assertNoHintComesUp(scenario)
            assertEquals("asked once, and not again", 1, asked.size)
        }
    }

    @Test
    fun turnedOffInTheAppNoHintComesUpAndNothingIsAsked() {
        CatchDev.isShakeHintEnabled = false
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            assertNoHintComesUp(scenario)
            assertEquals(0, asked.size)
        }
    }

    @Test
    fun itShowsOnceWithinTheIntervalAndWithAnIntervalOfZeroOnceEachLaunch() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario -> awaitHint(scenario) }

        // The app again, a moment later: within the seven days.
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario -> assertNoHintComesUp(scenario) }

        // A new launch of the app, in a new process: when it was shown is kept on the device.
        CatchDev.stopForTesting()
        start()
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario -> assertNoHintComesUp(scenario) }
        assertEquals("the config was fetched once: it is under a day old", 1, asked.size)

        // With an interval of 0 it shows at each launch, once.
        CatchDev.shakeHintIntervalDays = 0
        CatchDev.stopForTesting()
        start()
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario -> awaitHint(scenario) }
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario -> assertNoHintComesUp(scenario) }
    }

    /**
     * The hint is in the app's own window, and the screenshot is a picture of that window. So a
     * picture taken while the hint shows has the hint in it, which this test first makes sure of.
     * Then a tap on the hint opens the reporter, and the screenshot there is of the screen alone.
     */
    @Test
    fun aTapOpensTheReporterAndItsScreenshotHasNoHintInIt() {
        CatchDev.shakeHint.visibleMs = 120_000 // long enough to tap it on a slow device
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            val hint = awaitHint(scenario)
            awaitSlidIn(scenario, hint)
            val (place, window) = placeAndWindow(scenario, hint)

            val withHint = captureNow(scenario)
            assertFalse(
                "a picture of the window taken now shows the hint where it is ($place)",
                sameColour(withHint.pixelAt(place, window), CaptureHostActivity.HOST_COLOR),
            )

            onView(withId(R.id.catchdev_shake_hint)).perform(click())

            assertTheReportersScreenshotIsOfTheScreenAlone(place, window)
            assertNull("the hint left the window", hint.parent)
            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    /** The same for a shake, or the app's own button, while the hint shows. */
    @Test
    fun theScreenshotOfAReporterOpenedWhileTheHintShowsHasNoHintInIt() {
        CatchDev.shakeHint.visibleMs = 120_000
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            val hint = awaitHint(scenario)
            awaitSlidIn(scenario, hint)
            val (place, window) = placeAndWindow(scenario, hint)

            CatchDev.presentReporter()

            assertTheReportersScreenshotIsOfTheScreenAlone(place, window)
            assertNull(hint.parent)
            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    /** While the hint is still sliding in: it is taken away in mid-movement, and is nowhere in the picture. */
    @Test
    fun theScreenshotOfAReporterOpenedAsTheHintSlidesInHasNoHintInIt() {
        CatchDev.shakeHint.visibleMs = 120_000
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            val hint = awaitHint(scenario)
            var place = Rect()
            var window = Rect()
            scenario.onActivity { activity ->
                // In the same turn of the main thread as the first look at it: it has not moved far.
                val decor = activity.window.decorView
                val height = (48 * activity.resources.displayMetrics.density).toInt()
                window = Rect(0, 0, decor.width, decor.height)
                place = if (hint.isLaidOut) hint.placeIn(decor) else Rect(0, hint.bottomOfItsPlace(decor) - height, decor.width, hint.bottomOfItsPlace(decor))
                CatchDev.presentReporter()
            }

            waitForTag("catchdev.reporter.attachment.0")
            assertNull(hint.parent)
            // Wherever it was on its way across: the whole row it moves along is the screen's colour.
            tag("catchdev.reporter.attachment.0").check { view, notFound ->
                if (view == null) throw notFound
                val bitmap = (((view as ViewGroup).getChildAt(0) as ImageView).drawable as BitmapDrawable).bitmap
                val row = Rect(0, place.top, window.width(), place.bottom)
                for (x in 1..39) {
                    val pixel = bitmap.pixelAt(row, window, dx = x / 40f)
                    assertTrue(
                        "the screen's colour $x/40 of the way across the hint's row ($row), not #${Integer.toHexString(pixel)}",
                        sameColour(pixel, CaptureHostActivity.HOST_COLOR),
                    )
                }
            }
            tag("catchdev.reporter.cancel").perform(click())
        }
    }

    // MARK: - Helpers

    private fun assertTheReportersScreenshotIsOfTheScreenAlone(place: Rect, window: Rect) {
        waitForTag("catchdev.reporter.attachment.0")
        tag("catchdev.reporter.attachment.0").check { view, notFound ->
            if (view == null) throw notFound
            val bitmap = (((view as ViewGroup).getChildAt(0) as ImageView).drawable as BitmapDrawable).bitmap
            // The middle of where the hint was, and points towards its corners.
            for ((dx, dy) in listOf(0.5f to 0.5f, 0.25f to 0.4f, 0.75f to 0.4f, 0.25f to 0.6f, 0.75f to 0.6f)) {
                val pixel = bitmap.pixelAt(place, window, dx, dy)
                assertTrue(
                    "the screenshot shows the screen's colour where the hint was ($dx, $dy of $place), not #${Integer.toHexString(pixel)}",
                    sameColour(pixel, CaptureHostActivity.HOST_COLOR),
                )
            }
            val middle = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
            assertTrue("and it is a picture of the screen", sameColour(middle, CaptureHostActivity.HOST_COLOR))
        }
    }

    /** The pixel of a picture of [window] at a point of [place]: its middle, unless told otherwise. */
    private fun Bitmap.pixelAt(place: Rect, window: Rect, dx: Float = 0.5f, dy: Float = 0.5f): Int {
        val x = (place.left + place.width() * dx) / window.width() * width
        val y = (place.top + place.height() * dy) / window.height() * height
        return getPixel(x.toInt().coerceIn(0, width - 1), y.toInt().coerceIn(0, height - 1))
    }

    /** A picture of the host's window as the reporter takes it, taken now. */
    private fun captureNow(scenario: ActivityScenario<CaptureHostActivity>): Bitmap {
        val taken = AtomicReference<Bitmap?>()
        val done = CountDownLatch(1)
        scenario.onActivity { activity ->
            ScreenshotCapturer.capture(activity) { bitmap ->
                taken.set(bitmap)
                done.countDown()
            }
        }
        assertTrue("the capture ended", done.await(10, TimeUnit.SECONDS))
        return checkNotNull(taken.get()) { "the capture made no picture" }
    }

    /** Where the hint is in its window, and the window's size. */
    private fun placeAndWindow(scenario: ActivityScenario<CaptureHostActivity>, hint: View): Pair<Rect, Rect> {
        var place = Rect()
        var window = Rect()
        scenario.onActivity { activity ->
            val decor = activity.window.decorView
            if (hint.parent != null) place = hint.placeIn(decor)
            window = Rect(0, 0, decor.width, decor.height)
        }
        return place to window
    }

    /** Where the hint's place is in the window whose root is [decor], which is its parent: where it is once it has slid in. */
    private fun View.placeIn(decor: View): Rect {
        assertTrue("the hint is in the window's root view", parent === decor)
        return Rect(left, top, right, bottom)
    }

    /** The bottom of the hint's place, from the margin it was given: for a hint that has not been laid out yet. */
    private fun View.bottomOfItsPlace(decor: View): Int = decor.height - (layoutParams as ViewGroup.MarginLayoutParams).bottomMargin

    /** What covers the window's edges: the system bars and the cutout. */
    private fun barsAndCutout(decor: View): Rect {
        val insets = checkNotNull(decor.rootWindowInsets)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val covered = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return Rect(covered.left, covered.top, covered.right, covered.bottom)
        }
        @Suppress("DEPRECATION")
        return Rect(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
    }

    private fun hintIn(scenario: ActivityScenario<CaptureHostActivity>): View? {
        var hint: View? = null
        scenario.onActivity { activity -> hint = activity.window.decorView.findViewById(R.id.catchdev_shake_hint) }
        return hint
    }

    private fun awaitHint(scenario: ActivityScenario<CaptureHostActivity>, withinMs: Long = 30_000): View {
        val deadline = SystemClock.uptimeMillis() + withinMs
        while (SystemClock.uptimeMillis() < deadline) {
            hintIn(scenario)?.let { return it }
            SystemClock.sleep(50)
        }
        throw AssertionError("no hint came up within $withinMs ms; the config was asked for ${asked.size} time(s)")
    }

    private fun awaitSlidIn(scenario: ActivityScenario<CaptureHostActivity>, hint: View) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            var settled = false
            scenario.onActivity { settled = hint.translationX == 0f && hint.isLaidOut && hint.width > 0 }
            if (settled) {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                SystemClock.sleep(300) // and it has been drawn there
                return
            }
            SystemClock.sleep(50)
        }
        throw AssertionError("the hint did not slide in")
    }

    private fun awaitGone(scenario: ActivityScenario<CaptureHostActivity>, withinMs: Long) {
        val deadline = SystemClock.uptimeMillis() + withinMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (hintIn(scenario) == null) return
            SystemClock.sleep(100)
        }
        throw AssertionError("the hint was still there after $withinMs ms")
    }

    private fun awaitTheRequest() {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (asked.isEmpty() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertNotNull("the config was asked for", asked.firstOrNull())
    }

    /** There is nothing to wait for when none is coming, so watch: longer than the hint's second, several times over. */
    private fun assertNoHintComesUp(scenario: ActivityScenario<CaptureHostActivity>) {
        val watchUntil = SystemClock.uptimeMillis() + 4_000
        val seen = AtomicInteger()
        while (SystemClock.uptimeMillis() < watchUntil) {
            if (hintIn(scenario) != null) seen.incrementAndGet()
            SystemClock.sleep(100)
        }
        assertEquals("looks that found a hint", 0, seen.get())
    }

    private fun sameColour(a: Int, b: Int, tolerance: Int = 3) =
        abs(Color.red(a) - Color.red(b)) <= tolerance &&
            abs(Color.green(a) - Color.green(b)) <= tolerance &&
            abs(Color.blue(a) - Color.blue(b)) <= tolerance

    private fun tag(value: String) = onView(withTagValue(equalTo(value as Any)))

    private fun waitForTag(value: String, timeoutMs: Long = 30_000) {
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
