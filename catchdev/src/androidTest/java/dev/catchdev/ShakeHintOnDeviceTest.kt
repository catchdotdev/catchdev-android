package dev.catchdev

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.StrictMode
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.typeTextIntoFocusedView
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * The "Shake to Report" hint on a device, over a host app's screen: it comes up once the backend
 * has answered with its config, in the corner, clear of the system bars; it goes by itself; it
 * takes no tap and no focus, which go to the app's views under it; it waits while a dialog is over
 * its screen; and the screenshot the reporter takes has no hint in it.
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

    @get:Rule
    val whatHadTheFocus = WhatHadTheFocus()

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
                assertTrue("below the status bar", at.top >= clear.top)
                assertTrue("in the bottom half", at.top > decor.height / 2)
                val density = activity.resources.displayMetrics.density
                // The view reaches 24 dp past the pill on every side, for the phone and the shadows.
                val reach = 24 * density
                assertEquals("a pill 92 dp wide, at every font size", (92 + 48) * density, at.width().toFloat(), 1f)
                assertEquals("and 36 dp high", (36 + 48) * density, at.height().toFloat(), 1f)
                if (rightToLeft) {
                    assertEquals("the pill 16 dp from the end edge", clear.left + margin, at.left + reach, 2f)
                } else {
                    assertEquals("the pill 16 dp from the end edge", decor.width - clear.right - margin, at.right - reach, 2f)
                }
                assertTrue("the pill above the navigation bar", at.bottom - reach <= decor.height - clear.bottom - 12 * density + 1)
                assertFalse("it did not take the focus", hint.isFocused)
                assertEquals("Shake to report", hint.contentDescription)
            }

            // The screen around it still takes touches.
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
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            awaitHint(scenario)
            awaitCountedAsShown()
        }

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
        val before = lastShownAt()
        SystemClock.sleep(5) // so that the time it is shown at now is another
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            awaitHint(scenario)
            awaitCountedAsShown(before)
        }
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario -> assertNoHintComesUp(scenario) }
    }

    /**
     * A screen that closes before the hint has been up for a second, as a splash screen does: the
     * hint was seen by nobody, and comes up on the screen after it.
     */
    @Test
    fun aHintWhoseScreenClosedAtOnceComesUpOnTheNextScreen() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario -> awaitHint(scenario) }
        assertNull("not counted as shown", lastShownAt())

        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            awaitHint(scenario)
            awaitCountedAsShown()
        }
    }

    /** The config's request says which SDK asks, where Android would say which device: its model, its build, its Android version. */
    @Test
    fun theRequestForTheConfigSaysNothingAboutTheDevice() {
        ActivityScenario.launch(CaptureHostActivity::class.java).use { awaitTheRequest() }

        val request = asked.first()
        assertEquals("catchdev-android/${SdkInfo.VERSION}", request.getHeader("User-Agent"))
        val sent = request.headers.toString() + request.requestLine
        for (aboutTheDevice in listOf(Build.MODEL, Build.ID, Build.MANUFACTURER, "Dalvik", "Android ${Build.VERSION.RELEASE}")) {
            assertFalse("\"$aboutTheDevice\" in what was sent:\n$sent", sent.contains(aboutTheDevice, ignoreCase = true))
        }
    }

    /** An activity with a dialog's theme is a small floating window, with its buttons in its bottom corner. */
    @Test
    fun anActivityShownAsADialogGetsNoHint() {
        ActivityScenario.launch(HintDialogActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue("the test's dialog floats", it.window.isFloating) }
            awaitTheRequest()
            assertNoHintComesUp(scenario)
        }
        // The app's next screen is a whole one, and the hint is still due.
        ActivityScenario.launch(HintHostActivity::class.java).use { scenario -> awaitHint(scenario) }
    }

    /** Someone is typing in the app's search field when the hint slides in: what they type goes on going there. */
    @Test
    fun itTakesNoFocusFromTheFieldTheAppHasItIn() {
        CatchDev.shakeHint.visibleMs = 1_500
        ActivityScenario.launch(HintHostActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue("the app's field has the focus", it.field.isFocused) }
            val hint = awaitHint(scenario)
            awaitSlidIn(scenario, hint)
            scenario.onActivity {
                assertSame("the focus is where it was", it.field, it.currentFocus)
                assertFalse(hint.isFocused)
            }
            onView(withTagValue(equalTo(HintHostActivity.FIELD as Any))).perform(typeTextIntoFocusedView("kiln"))
            // A key goes by way of the keyboard, and on a busy device the last ones are still on
            // their way when the typing is said to be done.
            var typed = ""
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (typed != "kiln" && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { typed = it.field.text.toString() }
                if (typed != "kiln") SystemClock.sleep(50)
            }
            assertEquals("what was typed reached the field", "kiln", typed)

            awaitGone(scenario, withinMs = 15_000)
            scenario.onActivity { assertSame("and when the hint goes", it.field, it.currentFocus) }
        }
    }

    /**
     * An app drawn under the system bars, as every app that targets Android 15 is: the hint is
     * above the navigation bar. Then the bars are hidden while the hint shows, as a video player
     * or a game does, and the hint moves down to 16 dp above the bottom of the screen.
     */
    @Test
    fun onAScreenDrawnUnderTheBarsItIsAboveTheNavigationBarAndMovesWhenTheBarsGo() {
        assumeTrue("windows drawn edge to edge by request, and bars hidden by their type, are Android 11's", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        CatchDev.shakeHint.visibleMs = 120_000
        val launch = Intent(context, HintHostActivity::class.java).putExtra(HintHostActivity.EXTRA_EDGE_TO_EDGE, true)
        ActivityScenario.launch<HintHostActivity>(launch).use { scenario ->
            val hint = awaitHint(scenario)
            awaitSlidIn(scenario, hint)
            var bar = 0
            var tileBelow = 0f
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                val density = activity.resources.displayMetrics.density
                bar = barsAndCutout(decor).bottom
                // The view reaches 24 dp below the pill, for its shadow.
                tileBelow = decor.height - hint.bottom + 24 * density
                assertEquals("the pill is 12 dp above the navigation bar ($bar px)", bar + 12 * density, tileBelow, 2f)
            }
            assumeTrue("this device's navigation bar takes room at the bottom", bar > 0)

            scenario.onActivity { it.window.insetsController!!.hide(WindowInsets.Type.systemBars()) }

            val deadline = SystemClock.uptimeMillis() + 10_000
            var gap = 0f
            var barNow = -1
            while (SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { activity ->
                    val decor = activity.window.decorView
                    barNow = barsAndCutout(decor).bottom
                    gap = decor.height - hint.bottom + 24 * activity.resources.displayMetrics.density
                }
                if (barNow == 0 && gap < tileBelow - 2f) break
                SystemClock.sleep(100)
            }
            assumeTrue("this device hid its navigation bar", barNow == 0)
            scenario.onActivity { activity ->
                assertEquals("12 dp above the bottom of the screen, now nothing covers it", 12 * activity.resources.displayMetrics.density, gap, 2f)
                assertNotNull("the same hint, still up", hint.parent)
            }
        }
    }

    /**
     * `start` is called on the app's main thread, in `Application.onCreate`, where an app that
     * watches itself with StrictMode is told of every read of the disk. None is the hint's: not at
     * `start`, not as it shows, not as it goes.
     */
    @Test
    fun theHintReadsAndWritesNothingOnTheMainThread() {
        assumeTrue("StrictMode tells a listener from Android 9", Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
        val seen = CopyOnWriteArrayList<Throwable>()
        val teller = Executors.newSingleThreadExecutor()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var before: StrictMode.ThreadPolicy? = null
        CatchDev.stopForTesting()
        ShakeHintStore.file(context).delete()
        CatchDev.shakeHint.visibleMs = 1_500
        instrumentation.runOnMainSync {
            before = StrictMode.getThreadPolicy()
            StrictThread.listen(teller, seen)
            CatchDev.start(context, "hint-test-key", server.url("/").toString())
        }
        try {
            ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
                awaitHint(scenario)
                awaitCountedAsShown()
                awaitGone(scenario, withinMs = 20_000)
            }
        } finally {
            instrumentation.runOnMainSync { StrictMode.setThreadPolicy(before) }
        }
        teller.shutdown()
        assertTrue(teller.awaitTermination(10, TimeUnit.SECONDS))

        val theHints = seen.filter { violation -> violation.stackTrace.any { it.className.startsWith("dev.catchdev.ShakeHint") && !it.className.contains("Test") } }
        assertEquals(
            "what StrictMode saw the main thread do through the hint's classes:\n" +
                theHints.joinToString("\n") { v -> "${v.javaClass.simpleName}: " + v.stackTrace.filter { it.className.startsWith("dev.catchdev.") }.take(4).joinToString(" <- ") },
            0,
            theHints.size,
        )
    }

    /**
     * The hint is a notice, and takes no touch: an app's bottom bar is under it, and a tap on its
     * last tab, at the tab's middle, where the hint is, reaches the tab. No reporter opens. 0.2.5
     * took that tap and opened the reporter (a reviewer's test: "tab clicks=0 reporters opened=1").
     */
    @Test
    fun aTapOnTheBottomBarsLastTabUnderTheHintReachesTheTabAndOpensNoReporter() {
        CatchDev.shakeHint.visibleMs = 120_000 // long enough to tap on a slow device
        val reporters = countReporters()
        try {
            ActivityScenario.launch(BottomBarHostActivity::class.java).use { scenario ->
                val hint = awaitHint(scenario)
                awaitSlidIn(scenario, hint)
                scenario.onActivity { activity ->
                    val last = activity.tabs.last()
                    val tab = IntArray(2).also(last::getLocationInWindow)
                    val middle = Point(tab[0] + last.width / 2, tab[1] + last.height / 2)
                    val at = IntArray(2).also(hint::getLocationInWindow)
                    val covers = Rect(at[0], at[1], at[0] + hint.width, at[1] + hint.height)
                    assertTrue("the hint ($covers) is over the last tab's middle ($middle)", covers.contains(middle.x, middle.y))
                }

                tag("${BottomBarHostActivity.TAB}2").perform(click()) // a touch at the tab's middle, through the window

                var clicks = intArrayOf()
                scenario.onActivity { clicks = it.clicks.copyOf() }
                SystemClock.sleep(1_500) // a reporter that was opened would be on its way by now
                assertEquals("tab clicks=${clicks.toList()} reporters opened=${reporters.get()}", listOf(0, 0, 1), clicks.toList())
                assertEquals("reporters opened", 0, reporters.get())
                assertNotNull("the hint stays its time", hint.parent)
            }
        } finally {
            reporters.stop()
        }
    }

    /**
     * The pill as a device draws it: its colour at its end, and its words, whose two lines fit in
     * it at the device's font size (the pill does not grow with it).
     */
    @Test
    fun itIsAPillWithItsWordsInside() {
        ActivityScenario.launch(HintHostActivity::class.java).use { scenario ->
            val hint = awaitHint(scenario) as ShakeHintView
            awaitSlidIn(scenario, hint)
            scenario.onActivity {
                assertEquals(listOf("Shake", "Report"), hint.words)
                assertTrue("the words fit: ${hint.wordsWidthDp} dp", hint.wordsWidthDp <= ShakeHintView.WORDS_ROOM_DP + 0.01f)
                val picture = Bitmap.createBitmap(hint.width, hint.height, Bitmap.Config.ARGB_8888)
                hint.draw(Canvas(picture))
                val dp = it.resources.displayMetrics.density
                val end = picture.getPixel(((24 + 86) * dp).toInt(), ((24 + 18) * dp).toInt())
                assertEquals("the pill's colour at its end", hint.pillColor, end)
            }
        }
    }

    /**
     * The README's example of an app's own words is drawn inside the pill at the device's font
     * size. (`ShakeHintTest` keeps the README and [ReadmeWordsHostActivity.WORDS] the same.)
     */
    @Test
    fun theReadmesExampleOfOwnWordsFitsTheTile() {
        ActivityScenario.launch(ReadmeWordsHostActivity::class.java).use { scenario ->
            val hint = awaitHint(scenario) as ShakeHintView
            awaitSlidIn(scenario, hint)
            scenario.onActivity {
                assertEquals(ReadmeWordsHostActivity.WORDS, hint.words[1])
                assertTrue("inside the pill: ${hint.wordsWidthDp} dp", hint.wordsWidthDp <= ShakeHintView.WORDS_ROOM_DP + 0.01f)
            }
        }
    }

    /**
     * A screen reader is told the words as the hint slides in, and the tree it explores has no
     * hint: a double tap on a node that takes no click is a tap at its middle, which would reach
     * the tab under it. A tool that asks Android for every view (UI tests, with
     * `FLAG_INCLUDE_NOT_IMPORTANT_VIEWS`) still finds it by its words, as text.
     */
    @Test
    fun aScreenReaderFindsNoHintToDoubleTapAndATestThatAsksForEveryViewFindsItsWords() {
        CatchDev.shakeHint.visibleMs = 120_000
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val before = automation.serviceInfo
        try {
            ActivityScenario.launch(BottomBarHostActivity::class.java).use { scenario ->
                val hint = awaitHint(scenario)
                awaitSlidIn(scenario, hint)
                android.util.Log.i("CatchDevTest", "UiAutomation's flags as it comes: 0x" + Integer.toHexString(before.flags))
                automation.serviceInfo = automation.serviceInfo.apply {
                    flags = flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS.inv() // as a screen reader asks
                }
                waitFor({ "the bottom bar's tabs in the tree (seen: ${wordsIn(automation.rootInActiveWindow)})" }) {
                    nodesSaying(automation.rootInActiveWindow, "Favourites").takeIf { it.isNotEmpty() }
                }
                assertEquals("what a screen reader explores", emptyList<String>(), nodesSaying(automation.rootInActiveWindow, "Shake to report"))

                automation.serviceInfo = automation.serviceInfo.apply {
                    flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                }
                val found = waitFor({ "the hint, asked for with every view" }) { nodesSaying(automation.rootInActiveWindow, "Shake to report").takeIf { it.isNotEmpty() } }
                // The hint, one view that draws its words itself: text, which takes no click or focus.
                assertEquals("found by its words, as text that takes no click or focus", listOf("${TextView::class.java.name} clickable=false focusable=false"), found)
            }
        } finally {
            automation.serviceInfo = before
        }
    }

    /**
     * As it slides in, the hint's words reach an accessibility service as an announcement: what a
     * screen reader says. Listened for as a service hears it, through UiAutomation.
     */
    @Test
    fun aScreenReaderIsToldTheWordsAsItSlidesIn() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation // connected first: the app then has a service to tell
        val told = CopyOnWriteArrayList<String>()
        automation.setOnAccessibilityEventListener { event ->
            if (event.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT) told += event.text.joinToString()
        }
        try {
            ActivityScenario.launch(HintHostActivity::class.java).use { scenario ->
                val hint = awaitHint(scenario)
                awaitSlidIn(scenario, hint)
                waitFor({ "an announcement of the words (heard: $told)" }) { told.takeIf { "Shake to report" in it } }
                SystemClock.sleep(500)
                assertEquals("said once", 1, told.count { it == "Shake to report" })
            }
        } finally {
            automation.setOnAccessibilityEventListener(null)
        }
    }

    /** What each node that says [words] is, at [from] or below it, of those a person can see. */
    private fun nodesSaying(from: AccessibilityNodeInfo?, words: String): List<String> {
        if (from == null) return emptyList()
        val says = listOfNotNull(from.text, from.contentDescription).any { it.toString().equals(words, ignoreCase = true) }
        val here = if (from.isVisibleToUser && says) {
            listOf("${from.className} clickable=${from.isClickable} focusable=${from.isFocusable}")
        } else {
            emptyList()
        }
        return here + (0 until from.childCount).flatMap { nodesSaying(from.getChild(it), words) }
    }

    /** Every word in the tree at [from], for a failure's message. */
    private fun wordsIn(from: AccessibilityNodeInfo?): List<String> {
        if (from == null) return listOf("no window")
        val here = listOfNotNull(from.text, from.contentDescription).map { it.toString() }
        return here + (0 until from.childCount).flatMap { wordsIn(from.getChild(it)) }
    }

    private fun <T : Any> waitFor(what: () -> String, timeoutMs: Long = 5_000, found: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            found()?.let { return it }
            check(SystemClock.uptimeMillis() < deadline) { "${what()}: not within ${timeoutMs / 1000} s" }
            SystemClock.sleep(100)
        }
    }

    @Test
    fun theKeyboardsTabPassesTheHintBy() {
        CatchDev.shakeHint.visibleMs = 120_000
        val reporters = countReporters()
        try {
            ActivityScenario.launch(BottomBarHostActivity::class.java).use { scenario ->
                val hint = awaitHint(scenario)
                awaitSlidIn(scenario, hint)
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                instrumentation.setInTouchMode(false)
                scenario.onActivity { it.tabs.first().requestFocus() }
                val focused = ArrayList<String>()
                repeat(8) { press ->
                    instrumentation.sendKeyDownUpSync(if (press % 2 == 0) KeyEvent.KEYCODE_TAB else KeyEvent.KEYCODE_DPAD_RIGHT)
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { activity ->
                        val now = activity.currentFocus
                        focused += now?.tag?.toString() ?: now?.javaClass?.simpleName ?: "nothing"
                        assertFalse("the hint was focused after $focused", hint.isFocused || now === hint)
                    }
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
                SystemClock.sleep(1_500)
                assertEquals("reporters opened after Enter on $focused", 0, reporters.get())
                assertTrue("Tab reached the tabs: $focused", focused.any { it.startsWith(BottomBarHostActivity.TAB) })
            }
        } finally {
            reporters.stop()
        }
    }

    /**
     * The app shows a dialog as its screen resumes, a consent or a rating: nobody can read the hint
     * behind it, so it neither shows nor counts. Once the dialog is gone, it comes, and counts.
     * 0.2.5 showed it behind the dialog and counted it, so it was not due again for seven days.
     */
    @Test
    fun aDialogShownAsTheScreenResumesHoldsTheHintBackUntilItIsGone() {
        ActivityScenario.launch(DialogOnResumeHostActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue("the dialog is up", it.dialog?.isShowing == true) }
            awaitTheRequest()
            assertNoHintComesUp(scenario)
            assertNull("not counted as shown", lastShownAt())

            scenario.onActivity { it.dialog!!.dismiss() }

            awaitHint(scenario)
            awaitCountedAsShown()
        }
    }

    /** Counts the reporters that open, until [stop]. */
    private class Reporters(private val app: android.app.Application) : android.app.Application.ActivityLifecycleCallbacks {
        private val opened = AtomicInteger()
        fun get() = opened.get()
        fun stop() = app.unregisterActivityLifecycleCallbacks(this)
        override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {
            if (activity is ReporterActivity) {
                opened.incrementAndGet()
                activity.finish()
            }
        }
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    private fun countReporters(): Reporters {
        val app = context as android.app.Application
        return Reporters(app).also(app::registerActivityLifecycleCallbacks)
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

    /**
     * An app can hold its window's drawing back: an `OnPreDrawListener` that answers false, which
     * is how a splash screen is kept up and how a transition is postponed. Frames go by all the
     * while, and the screen goes on showing what was drawn last: the hint, though it has been
     * taken out of the window. A copy of the screen made then has the hint in it. The reporter's
     * picture has not: it is drawn from the window's views.
     */
    @Test
    fun theScreenshotOfAReporterOpenedWhileTheAppHoldsItsDrawingBackHasNoHintInIt() {
        CatchDev.shakeHint.visibleMs = 120_000
        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            val hint = awaitHint(scenario)
            awaitSlidIn(scenario, hint)
            val (place, window) = placeAndWindow(scenario, hint)
            assertFalse(
                "a picture of the window taken now shows the hint where it is ($place)",
                sameColour(captureNow(scenario).pixelAt(place, window), CaptureHostActivity.HOST_COLOR),
            )

            ScreenshotCapturer.lastCaptureMethod = null
            scenario.onActivity { activity ->
                holdDrawingBack(activity, forMs = 3_000)
                CatchDev.presentReporter()
            }

            assertTheReportersScreenshotIsOfTheScreenAlone(place, window)
            assertNull(hint.parent)
            assertEquals("drawn from the views, not copied from the screen", ScreenshotCapturer.Method.DRAW_VIEW, ScreenshotCapturer.lastCaptureMethod)
            tag("catchdev.reporter.cancel").perform(click())
        }
    }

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

    private fun hintIn(scenario: ActivityScenario<out Activity>): View? {
        var hint: View? = null
        scenario.onActivity { activity -> hint = activity.window.decorView.findViewById(R.id.catchdev_shake_hint) }
        return hint
    }

    private fun awaitHint(scenario: ActivityScenario<out Activity>, withinMs: Long = 30_000): View {
        val deadline = SystemClock.uptimeMillis() + withinMs
        while (SystemClock.uptimeMillis() < deadline) {
            hintIn(scenario)?.let { return it }
            SystemClock.sleep(50)
        }
        throw AssertionError("no hint came up within $withinMs ms; the config was asked for ${asked.size} time(s)")
    }

    private fun awaitSlidIn(scenario: ActivityScenario<out Activity>, hint: View) {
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

    private fun awaitGone(scenario: ActivityScenario<out Activity>, withinMs: Long) {
        val deadline = SystemClock.uptimeMillis() + withinMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (hintIn(scenario) == null) return
            SystemClock.sleep(100)
        }
        throw AssertionError("the hint was still there after $withinMs ms")
    }

    /**
     * Wait until the hint that is up counts as shown: it has been in place for a second. One whose
     * screen closes sooner was seen by nobody, and comes up again.
     */
    private fun awaitCountedAsShown(before: Long? = null) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            val at = ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt
            if (at != null && at != before) return
            SystemClock.sleep(50)
        }
        throw AssertionError("the hint was not counted as shown")
    }

    private fun lastShownAt(): Long? = ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt

    private fun awaitTheRequest() {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (asked.isEmpty() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertNotNull("the config was asked for", asked.firstOrNull())
    }

    /** There is nothing to wait for when none is coming, so watch: longer than the hint's second, several times over. */
    private fun assertNoHintComesUp(scenario: ActivityScenario<out Activity>) {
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
