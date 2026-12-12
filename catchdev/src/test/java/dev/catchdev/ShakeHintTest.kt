package dev.catchdev

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The "Shake to Report" hint in an app: when it shows, when it doesn't, how it looks, and what a
 * tap on it does. The app's backend here answers the hint's config with [answer], and keeps every
 * request for it in [asked].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShakeHintTest {
    class CafesActivity : HostActivity()
    class CafeActivity : HostActivity()

    @get:Rule
    val phone = Phone()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** What the backend answers a request for the config with. */
    @Volatile
    private var answer: () -> MockResponse = { config(""""enabled":true""") }
    private val asked = CopyOnWriteArrayList<RecordedRequest>()

    /** The time on the phone's clock. */
    @Volatile
    private var now = 1_800_000_000_000

    private val day = 24 * 60 * 60 * 1_000L

    @Before
    fun setUp() {
        phone.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/api/v1/feedback/config") return MockResponse().setResponseCode(404)
                asked += request
                return answer()
            }
        }
        CatchDev.shakeHint.clock = { now }
        CatchDev.isShakeHintEnabled = true // off in every other unit test: see UnitTestApp
    }

    @After
    fun tearDown() {
        CatchDev.shakeHint.awaitIdleForTesting()
        CatchDev.shakeHint.clock = System::currentTimeMillis
        CatchDev.shakeHintIntervalDays = 7
        CatchDev.isShakeToReportEnabled = true
        CatchDev.reporterAppearance = ReporterAppearance.AUTOMATIC
    }

    // MARK: - When it shows

    @Test
    fun itShowsOnceTheConfigHasBeenFetchedAndGoesByItself() {
        phone.startSdk()
        val cafes = phone.open(CafesActivity::class)
        assertNull("nothing shows as the screen opens", hint())

        settle()

        val hint = checkNotNull(hint()) { "no hint" }
        assertSame("in the window of the screen in front", cafes.window.decorView, hint.parent)
        assertEquals(1, asked.size)
        assertEquals("ck_test_key", asked.single().getHeader("x-access-token"))

        pass(3_000)
        assertNotNull("still there after three seconds", hint())
        pass(2_000)
        assertNull("gone after about four", hint())
        assertNull("and out of the window", hint.parent)
    }

    @Test
    fun itWaitsAboutASecondAfterTheScreenComesToTheFront() {
        firstLaunchShowsTheHint()
        pass(5_000)
        now += 8 * day
        CatchDev.shakeHint.awaitIdleForTesting()

        phone.open(CafeActivity::class)
        CatchDev.shakeHint.awaitIdleForTesting() // the config is asked for again, and arrives
        pass(900)
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0)
        assertNull("not yet", hint())

        pass(200)
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0)
        assertNotNull("after a second", hint())
    }

    @Test
    fun withoutAConfigThereIsNoHint() {
        answer = { MockResponse().setResponseCode(401) }
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertNull("the backend answered 401", hint())
        for (failure in listOf(404, 429, 500)) {
            answer = { MockResponse().setResponseCode(failure) }
            phone.goHomeAndComeBack()
            settle()
            assertNull("the backend answered $failure", hint())
        }
        pass(60_000)
        CatchDev.shakeHint.awaitIdleForTesting()
        assertEquals("asked once each time the app came to the front, and not again", 4, asked.size)
    }

    @Test
    fun anAnswerThatIsNotAConfigIsNoConfig() {
        answer = { MockResponse().setBody("<html>Sign in to the hotel's Wi-Fi</html>") }
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertNull(hint())
        assertNull("nothing was kept", ShakeHintStore(ShakeHintStore.file(context)).read().config)
    }

    @Test
    fun turnedOffInTheDashboardThereIsNoHint() {
        answer = { config(""""enabled":false""") }
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertNull(hint())
        assertEquals("the answer was fetched", 1, asked.size)
    }

    @Test
    fun turnedOffInTheAppThereIsNoHintAndNothingIsAsked() {
        CatchDev.isShakeHintEnabled = false
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertNull(hint())
        assertEquals(0, asked.size)

        // Turned on while the app is in front: the config is asked for, and the hint shows.
        CatchDev.isShakeHintEnabled = true
        settle()
        assertNotNull(hint())
        assertEquals(1, asked.size)
    }

    @Test
    fun withShakeToReportOffThereIsNoHintAndNothingIsAsked() {
        CatchDev.isShakeToReportEnabled = false
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertNull("a hint to shake, in an app that doesn't answer a shake", hint())
        assertEquals(0, asked.size)
    }

    @Test
    fun beforeTheSdkIsStartedThereIsNoHintAndNothingIsAsked() {
        CatchDev.start(context, "ck_test_key", "http://example.com") // refused: not started
        phone.open(CafesActivity::class)
        settle()
        assertNull(hint())
        assertEquals(0, asked.size)
    }

    @Test
    fun nothingIsAskedWhileTheAppIsNotOnScreen() {
        phone.startSdk()
        settle()
        assertEquals("a start with no screen, as in a process started for a receiver", 0, asked.size)
    }

    @Test
    fun switchingItOffTakesAHintThatShowsAway() {
        val hint = firstLaunchShowsTheHint()
        CatchDev.isShakeHintEnabled = false
        pass(0)
        assertNull(hint())
        assertNull(hint.parent)
    }

    // MARK: - How often

    @Test
    fun itShowsOnceInTheIntervalAndAgainAfterIt() {
        firstLaunchShowsTheHint()
        pass(5_000)

        phone.goHomeAndComeBack()
        settle()
        assertNull("a moment later", hint())

        now += 6 * day
        phone.goHomeAndComeBack()
        settle()
        assertNull("six days later", hint())

        now += 2 * day
        phone.goHomeAndComeBack()
        settle()
        assertNotNull("eight days later", hint())
    }

    @Test
    fun aLongerIntervalIsKept() {
        CatchDev.shakeHintIntervalDays = 30
        firstLaunchShowsTheHint()
        pass(5_000)
        now += 8 * day
        phone.goHomeAndComeBack()
        settle()
        assertNull("eight days later, with an interval of 30", hint())
    }

    @Test
    fun whenItWasShownOutlivesTheProcess() {
        firstLaunchShowsTheHint()
        pass(5_000)
        phone.loseTheProcessAndComeBack()
        settle()
        assertNull("a new process, a moment later", hint())
    }

    @Test
    fun anIntervalOfZeroIsOnceEachLaunchAndNotOnEachReturnToTheApp() {
        CatchDev.shakeHintIntervalDays = 0
        firstLaunchShowsTheHint()
        pass(5_000)

        phone.goHomeAndComeBack()
        settle()
        assertNull("back in the app, in the same process", hint())
        phone.open(CafeActivity::class)
        settle()
        assertNull("another screen, in the same process", hint())

        phone.loseTheProcessAndComeBack()
        settle()
        assertNotNull("the next launch", hint())
    }

    @Test
    fun aNegativeIntervalIsZero() {
        CatchDev.shakeHintIntervalDays = -5
        assertEquals(0, CatchDev.shakeHintIntervalDays)
    }

    @Test
    fun aClockSetBackDoesNotSilenceTheHint() {
        firstLaunchShowsTheHint()
        pass(5_000)
        now -= 400 * day // the clock was a year ahead when the hint showed
        phone.goHomeAndComeBack()
        settle()
        assertNotNull(hint())
    }

    // MARK: - The config on the device

    @Test
    fun theConfigIsFetchedOnceADay() {
        firstLaunchShowsTheHint()
        assertEquals(1, asked.size)

        now += 23 * 60 * 60 * 1_000L
        phone.goHomeAndComeBack()
        settle()
        assertEquals("23 hours later", 1, asked.size)

        now += 2 * 60 * 60 * 1_000L
        phone.goHomeAndComeBack()
        settle()
        assertEquals("25 hours later", 2, asked.size)

        phone.goHomeAndComeBack()
        settle()
        assertEquals("and not again", 2, asked.size)
    }

    @Test
    fun aFetchedConfigShowsTheHintWithoutTheBackend() {
        CatchDev.shakeHintIntervalDays = 0
        firstLaunchShowsTheHint()
        pass(5_000)

        // The next launch, a week later, with the backend down: the config kept is used, and stays.
        now += 7 * day
        answer = { MockResponse().setResponseCode(503) }
        phone.loseTheProcessAndComeBack()
        settle()
        assertNotNull(hint())
        assertEquals("the backend was asked", 2, asked.size)
        assertNotNull(ShakeHintStore(ShakeHintStore.file(context)).read().config)
    }

    @Test
    fun aNewAnswerReplacesTheOneKept() {
        CatchDev.shakeHintIntervalDays = 0
        firstLaunchShowsTheHint()
        pass(5_000)

        now += 2 * day
        answer = { config(""""enabled":false""") }
        phone.loseTheProcessAndComeBack()
        settle()
        // The hint may show this once with the answer from before, while the new one is on its way.
        pass(5_000)

        phone.loseTheProcessAndComeBack()
        settle()
        assertNull("turned off in the dashboard since", hint())
    }

    @Test
    fun aConfigFetchedWithOneKeyIsNotUsedWithAnother() {
        firstLaunchShowsTheHint()
        pass(5_000)
        now += 8 * day

        // The app is started with another key, for which the backend has no answer.
        answer = { MockResponse().setResponseCode(401) }
        phone.loseTheActivityAndComeBack {
            CatchDev.stopForTesting()
            phone.startSdk(key = "ck_another_app")
        }
        settle()
        assertNull("the hint is due, and the first key's config says to show it", hint())
        assertEquals("ck_another_app", asked.last().getHeader("x-access-token"))

        // With the first key again, the config kept for it is still good.
        phone.loseTheProcessAndComeBack()
        settle()
        assertNotNull(hint())
    }

    @Test
    fun oneRequestAtATimeHoweverOftenItIsAskedFor() {
        answer = { config(""""enabled":true""").setBodyDelay(300, TimeUnit.MILLISECONDS) }
        phone.startSdk()
        phone.open(CafesActivity::class)
        repeat(5) { CatchDev.shakeHint.refresh() }
        phone.goHomeAndComeBack()
        settle()
        assertEquals(1, asked.size)
        assertNotNull(hint())
    }

    @Test
    fun resetKeepsTheConfigAndWhenTheHintWasShown() {
        firstLaunchShowsTheHint()
        pass(5_000)

        CatchDev.reset() // the user signed out: neither is theirs

        val saved = ShakeHintStore(ShakeHintStore.file(context)).read()
        assertNotNull(saved.config)
        assertEquals(now, saved.lastShownAt)
        phone.goHomeAndComeBack()
        settle()
        assertNull("not shown again to the next person, within the interval", hint())
        assertEquals("and not fetched again", 1, asked.size)
    }

    // MARK: - Where it is, and when it leaves

    @Test
    fun itLeavesWithItsScreen() {
        val hint = firstLaunchShowsTheHint()
        val cafes = hint.context

        phone.open(CafeActivity::class) // the first screen is paused, then stopped

        assertNull(hint())
        assertNull("out of the window of the screen that left", hint.parent)
        pass(10_000)
        assertNull("and it does not follow to the next screen, within the interval", hint())
        assertTrue(cafes is CafesActivity)
    }

    @Test
    fun itLeavesWhenTheAppGoesToTheBackground() {
        val hint = firstLaunchShowsTheHint()
        phone.goHomeAndComeBack { assertNull(hint.parent) }
    }

    @Test
    fun aHintOnItsWayIsCalledOffWhenItsScreenLeaves() {
        phone.startSdk()
        phone.open(CafesActivity::class)
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0)
        pass(500) // the config is there, the second is not over
        phone.goHomeAndComeBack {
            pass(5_000)
            CatchDev.shakeHint.awaitIdleForTesting()
            pass(0)
            assertNull(hint())
            assertNull("it was not shown, so it is still due", ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)
        }
        settle()
        assertNotNull("back in the app", hint())
    }

    @Test
    fun itSitsInTheBottomEndCornerClearOfTheEdges() {
        val hint = firstLaunchShowsTheHint()
        val params = hint.layoutParams as FrameLayout.LayoutParams
        val density = hint.resources.displayMetrics.density
        assertEquals(Gravity.BOTTOM or Gravity.END, params.gravity)
        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, params.width)
        assertTrue("16 dp from the side edges", params.leftMargin >= 16 * density && params.rightMargin >= 16 * density)
        // The view is 48 dp high around a capsule of 40: its margin is 4 dp less than the capsule's 16.
        assertTrue("16 dp from the bottom", params.bottomMargin >= 12 * density)
        pass(1_000)
        assertEquals("slid in to its place", 0f, hint.translationX)
    }

    // MARK: - How it looks

    @Test
    fun itIsOneButtonThatSaysShakeToReport() {
        val hint = firstLaunchShowsTheHint()
        val density = hint.resources.displayMetrics.density

        assertEquals(R.id.catchdev_shake_hint, hint.id)
        assertEquals("Shake to Report", hint.contentDescription)
        assertEquals(Button::class.java.name, hint.accessibilityClassName)
        assertTrue(hint.isClickable && hint.isFocusable)
        assertFalse("it does not take the focus", hint.isFocused)
        assertTrue("a touch target of 48 dp", hint.minimumHeight >= 48 * density)

        val text = hint.getChildAt(1) as TextView
        assertEquals("Shake to Report", text.text)
        assertEquals(13f * hint.resources.displayMetrics.scaledDensity, text.textSize, 0.01f)
        // The words and the picture are not read out a second time.
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, text.importantForAccessibility)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, hint.getChildAt(0).importantForAccessibility)
        assertTrue(hint.getChildAt(0) is ImageView)

        // A capsule 40 dp high, drawn in the middle of the 48.
        val capsule = hint.background as InsetDrawable
        assertTrue(capsule.drawable is GradientDrawable)
        hint.measure(0, 0)
        hint.layout(0, 0, hint.measuredWidth, hint.measuredHeight)
        hint.draw(Canvas(Bitmap.createBitmap(hint.width, hint.height, Bitmap.Config.ARGB_8888)))
        assertEquals(48 * density, hint.height.toFloat(), 1f)
        assertEquals(40 * density, capsule.drawable!!.bounds.height().toFloat(), 1f)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun onALightScreenItIsDarkWithLightWords() {
        val hint = firstLaunchShowsTheHint()
        assertEquals(0xFF18181B.toInt(), hint.capsuleColor)
        assertEquals(0xFFFAFAFA.toInt(), hint.contentColor)
        assertEquals("a radius of 14 dp", 14 * hint.resources.displayMetrics.density, hint.cornerRadiusPx)
        assertEquals(hint.contentColor, (hint.getChildAt(1) as TextView).currentTextColor)
        assertEquals("the picture has the words' colour", hint.contentColor, (hint.getChildAt(0) as ImageView).imageTintList!!.defaultColor)
    }

    @Test
    @Config(qualifiers = "night")
    fun onADarkScreenItIsLightWithDarkWords() {
        val hint = firstLaunchShowsTheHint()
        assertEquals(0xFFFAFAFA.toInt(), hint.capsuleColor)
        assertEquals(0xFF18181B.toInt(), hint.contentColor)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun anAppThatSaysItIsDarkGetsTheDarkScreensHint() {
        CatchDev.reporterAppearance = ReporterAppearance.DARK
        val hint = firstLaunchShowsTheHint()
        assertEquals(0xFFFAFAFA.toInt(), hint.capsuleColor)
    }

    @Test
    @Config(qualifiers = "night")
    fun theDashboardsColoursAndRadiusAreUsed() {
        answer = { config(""""enabled":true,"cornerRadius":6,"backgroundColor":"#1D4ED8","textColor":"#FEF3C7"""") }
        val hint = firstLaunchShowsTheHint()
        assertEquals(0xFF1D4ED8.toInt(), hint.capsuleColor)
        assertEquals(0xFFFEF3C7.toInt(), hint.contentColor)
        assertEquals(6 * hint.resources.displayMetrics.density, hint.cornerRadiusPx)
        assertEquals(hint.contentColor, (hint.getChildAt(1) as TextView).currentTextColor)
        assertEquals(hint.contentColor, (hint.getChildAt(0) as ImageView).imageTintList!!.defaultColor)
        val capsule = (hint.background as InsetDrawable).drawable as GradientDrawable
        assertEquals(hint.capsuleColor, capsule.color!!.defaultColor)
        assertEquals(hint.cornerRadiusPx, capsule.cornerRadius)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun oneColourFromTheDashboardLeavesTheOtherAsItWas() {
        answer = { config(""""enabled":true,"backgroundColor":"teal","textColor":"#FEF3C7"""") }
        val hint = firstLaunchShowsTheHint()
        assertEquals("a colour that is no colour is the hint's own", 0xFF18181B.toInt(), hint.capsuleColor)
        assertEquals(0xFFFEF3C7.toInt(), hint.contentColor)
    }

    @Test
    fun theRadiusIsAtMostHalfTheCapsulesHeight() {
        answer = { config(""""enabled":true,"cornerRadius":24""") }
        val hint = firstLaunchShowsTheHint()
        assertEquals(20 * hint.resources.displayMetrics.density, hint.cornerRadiusPx)
    }

    // MARK: - A tap, and the screenshot

    @Test
    fun aTapTakesItAwayAndOpensTheReporter() {
        val hint = firstLaunchShowsTheHint()
        val cafes = hint.context as CafesActivity

        hint.performClick()

        assertNull("gone at the tap", hint())
        assertNull(hint.parent)
        pass(500)
        val opened = checkNotNull(shadowOf(cafes).nextStartedActivity) { "the reporter did not open" }
        assertEquals(ReporterActivity::class.java.name, opened.component!!.className)
    }

    /**
     * The picture is taken of the app's window, which the hint is in. Taking the hint out of the
     * window is not enough: until the window has been drawn again, it is still in what a copy of
     * the window gets. Here, only that the reporter is left for later frames; that the picture
     * has no hint in it is tested on a device (ShakeHintOnDeviceTest).
     */
    @Test
    fun theReporterIsNotOpenedInTheSameFrameTheHintIsTakenAway() {
        val hint = firstLaunchShowsTheHint()
        val cafes = hint.context as CafesActivity
        pass(1_000) // the hint has slid in, and nothing moves

        CatchDev.presentReporter() // as a shake does
        shadowOf(Looper.getMainLooper()).runOneTask()

        assertNull("out of the window", hint.parent)
        assertNull("no reporter, and no screenshot, yet", shadowOf(cafes).nextStartedActivity)
        pass(500)
        assertNotNull(shadowOf(cafes).nextStartedActivity)
    }

    @Test
    fun withNoHintShowingTheReporterOpensAtOnce() {
        firstLaunchShowsTheHint()
        pass(10_000) // long gone
        CatchDev.presentReporter()
        pass(0)
        assertNotNull(shadowOf(phoneFront()).nextStartedActivity)
    }

    @Test
    fun noHintComesUpWhileTheReporterIsOnItsWay() {
        phone.startSdk()
        phone.open(CafesActivity::class)
        CatchDev.shakeHint.awaitIdleForTesting()
        CatchDev.presentReporter() // within the hint's first second
        pass(0)
        // The reporter's own activity is not opened here, so the app's screen stays in front.
        pass(1_500)
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0)
        assertNull(hint())
    }

    // MARK: - Helpers

    private fun config(fields: String) = MockResponse().setBody("""{"shakeHint":{$fields}}""")

    /** The app's first launch: it starts the SDK, opens its first screen, and the hint comes up. */
    private fun firstLaunchShowsTheHint(): ShakeHintView {
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        return checkNotNull(hint()) { "no hint on the first launch" }
    }

    private fun phoneFront() = CatchDev.shakeHint.frontForTesting()!!

    private fun hint(): ShakeHintView? = CatchDev.shakeHint.viewForTesting()

    /**
     * Let everything the hint has under way come to its end: the request for the config, the
     * second it waits, the look at what is kept, and the hint itself if one is due. Under two
     * seconds of the phone's time pass, so a hint that came up is still up.
     */
    private fun settle() {
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0) // what the request posted when it ended
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(1_100)
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0)
    }

    /** Let [ms] of the phone's time pass on the main thread. */
    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
}
