package dev.catchdev

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Insets
import android.hardware.Sensor
import android.hardware.SensorManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.graphics.Rect
import android.view.Gravity
import android.widget.LinearLayout
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.EditText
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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.abs
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSensor
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The "Shake to Report" hint in an app: when it shows, when it doesn't, how it looks, and that a
 * tap on it is the app's, not the hint's. The app's backend here answers the hint's config with [answer], and keeps every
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

    /** A phone can be shaken. Robolectric's has no sensors until it is given one. */
    private val accelerometer: Sensor = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)

    /** What the backend answers a request for the config with. */
    @Volatile
    private var answer: () -> MockResponse = { config(""""enabled":true""") }
    private val asked = CopyOnWriteArrayList<RecordedRequest>()

    /** The time on the phone's clock. */
    @Volatile
    private var now = 1_800_000_000_000

    private val day = 24 * 60 * 60 * 1_000L

    private companion object {
        const val OWN_WORDS = "Shake your phone to tell us what went wrong, any time at all"
    }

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
        shadowOf(context.getSystemService(Context.SENSOR_SERVICE) as SensorManager).addSensor(accelerometer)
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
        for (failure in listOf(401, 404, 429, 500)) {
            asked.clear()
            answer = { MockResponse().setResponseCode(failure) }
            // Each in a launch of its own, on a device that has no config.
            CatchDev.stopForTesting()
            phone.startSdk()
            phone.open(CafesActivity::class)
            settle()
            assertNull("the backend answered $failure", hint())
            pass(60_000)
            CatchDev.shakeHint.awaitIdleForTesting()
            assertEquals("asked once, and not again", 1, asked.size)
        }
    }

    // MARK: - A backend that fails

    /**
     * A failed request keeps nothing, so nothing on the device says "asked today". What stops the
     * SDK asking at every return to the app is kept in memory: after a failure, not again for an
     * hour in this run of the app.
     */
    @Test
    fun aBackendThatFailsIsNotAskedAgainForAnHour() {
        answer = { MockResponse().setResponseCode(500) }
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        repeat(10) {
            now += 60_000
            phone.goHomeAndComeBack()
            settle()
        }
        assertEquals("one launch and ten returns to the app in ten minutes", 1, asked.size)

        now += 49 * 60_000 // 59 minutes after the failure
        phone.goHomeAndComeBack()
        settle()
        assertEquals(1, asked.size)

        now += 2 * 60_000
        phone.goHomeAndComeBack()
        settle()
        assertEquals("an hour later", 2, asked.size)
        assertNull(hint())

        // And once it answers, the hint comes.
        answer = { config(""""enabled":true""") }
        now += 61 * 60_000
        phone.goHomeAndComeBack()
        settle()
        assertEquals(3, asked.size)
        assertNotNull(hint())
    }

    @Test
    fun aBackendThatAsksForLongerIsLeftAloneForThatLong() {
        answer = { MockResponse().setResponseCode(429).setHeader("retry-after", "7200") }
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()

        now += 119 * 60_000
        phone.goHomeAndComeBack()
        settle()
        assertEquals("a minute short of the two hours it asked for", 1, asked.size)

        now += 2 * 60_000
        phone.goHomeAndComeBack()
        settle()
        assertEquals(2, asked.size)
    }

    /** The wait is one key's and endpoint's: an app that starts with another key is not kept waiting by the first. */
    @Test
    fun theWaitAfterAFailureIsNotAnotherKeys() {
        answer = { MockResponse().setResponseCode(500) }
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertEquals(1, asked.size)

        phone.startSdk(key = "ck_another_key")
        settle()

        assertEquals(listOf("ck_test_key", "ck_another_key"), asked.map { it.getHeader("x-access-token") })
    }

    /**
     * Turning the phone makes the screen again: for a moment the app has no screen started, which
     * is how the SDK tells that an app came back. It did not, and nothing is asked.
     */
    @Test
    fun turningThePhoneIsNotTheAppComingBack() {
        answer = { MockResponse().setResponseCode(500) }
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertEquals(1, asked.size)

        now += 2 * 60 * 60_000 // long after the wait: a return to the app would ask
        repeat(5) {
            phone.rotate()
            settle()
        }
        assertEquals("five turns of the phone", 1, asked.size)

        phone.goHomeAndComeBack()
        settle()
        assertEquals("and the app coming back does ask", 2, asked.size)
    }

    /** The disk is full: the config can't be kept. It is used all the same, and not fetched at every return. */
    @Test
    fun aConfigThatCouldNotBeWrittenIsUsedAndNotFetchedAgain() {
        val file = ShakeHintStore.file(context)
        file.parentFile!!.mkdirs()
        assertTrue(file.parentFile!!.setWritable(false)) // nothing can be written beside the file: no write succeeds
        try {
            val hint = firstLaunchShowsTheHint()
            assertNull("nothing was written", ShakeHintStore(file).read().config)
            pass(6_000)
            assertNull(hint.parent)

            repeat(5) {
                now += 60_000
                phone.goHomeAndComeBack()
                settle()
            }
            assertEquals("fetched once", 1, asked.size)
        } finally {
            file.parentFile!!.setWritable(true)
        }
    }

    /**
     * With no file to write, when the hint was shown is known only to this process, and that is
     * enough for the interval to hold while it lives.
     */
    @Test
    fun whenTheFileCannotBeWrittenTheHintStillShowsOnceInThisRunOfTheApp() {
        val file = ShakeHintStore.file(context)
        val hint = firstLaunchShowsTheHint() // the config is kept
        assertNotNull(ShakeHintStore(file).read().config)
        assertTrue(file.parentFile!!.setWritable(false)) // from here no write succeeds
        try {
            pass(6_000)
            assertNull(hint.parent)
            assertNull("when it was shown could not be written", ShakeHintStore(file).read().lastShownAt)

            var shown = 0
            repeat(5) {
                now += 60_000
                phone.open(CafeActivity::class)
                settle()
                if (hint() != null) shown++
                pass(6_000)
                phone.back()
                settle()
                if (hint() != null) shown++
                pass(6_000)
            }
            assertEquals("hints in ten more screens, with an interval of seven days", 0, shown)
        } finally {
            file.parentFile!!.setWritable(true)
        }
    }

    /**
     * What is kept in memory stands in for what could not be written, and for nothing else: the
     * file is what the SDK knows. An app that clears its files starts the hint again.
     */
    @Test
    fun onceWrittenTheFileIsWhatTheSdkGoesBy() {
        val hint = firstLaunchShowsTheHint()
        pass(6_000)
        assertNull(hint.parent)
        CatchDev.shakeHint.awaitIdleForTesting()
        assertNotNull(ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)

        assertTrue(ShakeHintStore.file(context).delete())
        phone.goHomeAndComeBack()
        settle()

        assertEquals("asked again", 2, asked.size)
        assertNotNull("and shown again", hint())
    }

    // MARK: - A hint nobody saw

    /**
     * A splash screen is in front for a moment and opens the app's first screen. A hint that had
     * just slid in over it was seen by nobody: it comes up on the screen that follows, and
     * only once it has been there for a second is it counted as shown.
     */
    @Test
    fun aHintItsScreenTookAwayBeforeAnyoneSawItComesUpOnTheNextScreen() {
        val onSplash = firstLaunchShowsTheHint() // it has only just slid in
        phone.open(CafeActivity::class, inPlace = true) // the splash is over

        assertNull("it does not follow the splash", onSplash.parent)
        CatchDev.shakeHint.awaitIdleForTesting()
        assertNull("not counted as shown", ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)

        settle()
        val hint = checkNotNull(hint()) { "no hint on the screen after the splash" }
        assertSame(phoneFront(), hint.context)
        pass(1_300) // slid in, and there for a second
        CatchDev.shakeHint.awaitIdleForTesting()
        assertEquals(now, ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)
    }

    @Test
    fun aHintCutShortByTurningThePhoneComesBack() {
        firstLaunchShowsTheHint()
        phone.rotate()
        assertNull("gone with the screen that was turned", hint())

        settle()
        val hint = checkNotNull(hint()) { "no hint on the screen as it is now" }
        assertSame(phoneFront(), hint.context)
    }

    /** It is not counted the moment it is put in the window, and it is once it has been in place for a second. */
    @Test
    fun aHintCountsAsShownOnceItHasBeenInPlaceForASecond() {
        firstLaunchShowsTheHint() // it has slid in, and its phone has wiggled: under a second in place
        CatchDev.shakeHint.awaitIdleForTesting()
        assertNull(ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)

        pass(400)
        CatchDev.shakeHint.awaitIdleForTesting()
        assertEquals(now, ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)
    }

    /**
     * The app shows a dialog as its screen resumes (a consent, a rating): the screen's window has
     * not the focus, and nobody can read the hint behind the dialog. It does not show, nor count,
     * until the dialog is gone; then it comes a second later.
     */
    @Test
    fun whileTheScreensWindowHasNotTheFocusNoHintShowsNorCounts() {
        phone.startSdk()
        val screen = Robolectric.buildActivity(CafesActivity::class.java).setup() // resumed; a dialog has the focus
        settle()
        pass(10_000)
        assertNull("no hint behind the dialog", hint())
        assertFalse("nothing counted", countedAsShown())

        screen.windowFocusChanged(true) // the dialog is gone
        pass(900)
        assertNull("a second after, not at once", hint())
        pass(200)
        assertNotNull("then the hint", hint())
        pass(1_000)
        assertTrue(countedAsShown())
    }

    /** A dialog over a hint that has not been up a second yet: it goes, uncounted, and comes back after the dialog. */
    @Test
    fun aHintADialogCameOverBeforeItCountedComesBackAfterIt() {
        phone.startSdk()
        val screen = Robolectric.buildActivity(CafesActivity::class.java).setup().windowFocusChanged(true)
        settle()
        assertNotNull(hint())
        screen.windowFocusChanged(false)
        pass(2_000)
        assertNull("gone under the dialog", hint())
        assertFalse("not counted", countedAsShown())

        screen.windowFocusChanged(true)
        pass(1_100)
        assertNotNull("back", hint())
        pass(1_000)
        assertTrue(countedAsShown())
    }

    /** A screen that waited for the focus beside the one in front is let go once it is gone. */
    class WaitingActivity : HostActivity()

    @Test
    fun aScreenThatWaitedForTheFocusIsReleasedWhenItIsDestroyed() {
        phone.startSdk()
        val waiting = Robolectric.buildActivity(WaitingActivity::class.java).setup() // resumed, no focus
        pass(3_000)
        assertNull(hint())
        assertNotNull("it waits for the focus", awaitingFocus())
        val beside = Robolectric.buildActivity(CafeActivity::class.java).setup().windowFocusChanged(true)
        pass(1_500)

        waiting.pause().stop().destroy()

        assertNull("waiting no more for a screen that is gone", awaitingFocus())
        beside.pause()
    }

    /** Whatever the SDK keeps while a screen waits for the focus holds that screen only weakly. */
    @Test
    fun theScreenWaitingForTheFocusIsHeldOnlyWeakly() {
        phone.startSdk()
        Robolectric.buildActivity(WaitingActivity::class.java).setup() // resumed, no focus
        pass(3_000)
        val listener = checkNotNull(awaitingFocus()).second!!
        val held = listener.javaClass.declaredFields.map { it.apply { isAccessible = true }.get(listener) }
        assertTrue("the listener holds no activity: $held", held.none { it is Activity })
    }

    private fun awaitingFocus(): Pair<*, *>? =
        ShakeHint::class.java.getDeclaredField("awaitingFocus").apply { isAccessible = true }.get(CatchDev.shakeHint) as Pair<*, *>?

    /** A tap where it is is the app's: it counts nothing, and the hint stays its time. */
    @Test
    fun aTapWhereTheHintIsDoesNotCountItAsShown() {
        val hint = firstLaunchShowsTheHint()
        tapTheMiddleOf(hint)
        CatchDev.shakeHint.awaitIdleForTesting()
        assertNull(ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)
        assertSame("still up", hint, hint())
    }

    /**
     * An app that moves from screen to screen faster than a hint can be read must not have one
     * sliding in on every screen for ever: three, and no more until the app is launched again.
     */
    @Test
    fun afterThreeHintsCutShortThereAreNoMoreInThisRunOfTheApp() {
        firstLaunchShowsTheHint()
        for (attempt in 2..3) {
            phone.open(if (attempt % 2 == 0) CafeActivity::class else CafesActivity::class, inPlace = true)
            settle()
            assertNotNull("hint $attempt", hint())
        }
        phone.open(CafeActivity::class, inPlace = true)
        settle()
        assertNull("a fourth", hint())
        pass(10_000)
        phone.goHomeAndComeBack()
        settle()
        assertNull("or later in the same run", hint())
        assertNull("nobody saw one", ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)

        phone.loseTheProcessAndComeBack() // the next launch
        settle()
        assertNotNull(hint())
    }

    @Test
    fun withAnIntervalOfZeroAHintCutShortComesBackToo() {
        CatchDev.shakeHintIntervalDays = 0
        firstLaunchShowsTheHint()
        phone.open(CafeActivity::class, inPlace = true)
        settle()
        assertNotNull(hint())
    }

    // MARK: - Where it never shows

    /**
     * An activity with a dialog's theme is a small window that floats over the app, and its bottom
     * corner is where its buttons are.
     */
    @Test
    fun aScreenThatIsADialogGetsNoHint() {
        phone.startSdk()
        val dialog = phone.open(CafesActivity::class, aboveSuper = { setTheme(android.R.style.Theme_Material_Light_Dialog) })
        assertTrue("the test's dialog is one", dialog.window.isFloating)
        settle()
        assertNull(hint())
        assertNull(dialog.window.decorView.findViewById<View>(R.id.catchdev_shake_hint))

        // The app's next screen is a whole one, and the hint is still due.
        phone.open(CafeActivity::class, inPlace = true)
        settle()
        assertNotNull(hint())
    }

    /** A television, a Chromebook, some tablets: there is no shake to report with, so nothing to say and nothing to ask. */
    @Test
    fun onADeviceThatCannotBeShakenThereIsNoHintAndNothingIsAsked() {
        shadowOf(context.getSystemService(Context.SENSOR_SERVICE) as SensorManager).removeSensor(accelerometer)
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertNull(hint())
        assertEquals(0, asked.size)
    }

    /** The SDK's own screens are not the app's: the reporter is no place to say "Shake to Report". */
    @Test
    fun theSdksOwnScreensAreNotOnesTheHintLooksAt() {
        phone.startSdk()
        phone.open(CafesActivity::class)
        CatchDev.shakeHint.awaitIdleForTesting() // the config is there, the hint's second is not over
        phone.openTheReporterAndCancel { reporter ->
            assertFalse("no screen for the hint", ShakeHint.mayHost(reporter))
            assertNull("the hint takes no screen to be in front", CatchDev.shakeHint.frontForTesting())
            settle()
            pass(2_000)
            assertNull(hint())
            assertNull(reporter.window.decorView.findViewById<View>(R.id.catchdev_shake_hint))
        }
    }

    // MARK: - Nothing it does reaches the app

    /** A screen whose resources fail for the SDK's string, as a broken resource merge or a plug-in framework's would. */
    class BrokenResourcesActivity : HostActivity() {
        @Suppress("DEPRECATION")
        override fun getResources(): Resources {
            val real = super.getResources()
            return object : Resources(real.assets, real.displayMetrics, real.configuration) {
                override fun getText(id: Int): CharSequence {
                    if (id == R.string.catchdev_shake_hint) throw NotFoundException("String resource ID #0x${Integer.toHexString(id)}")
                    return super.getText(id)
                }
            }
        }
    }

    /**
     * The hint is an extra. When it can't be built, the app gets no hint and no exception: this
     * one would otherwise be thrown on the app's main thread, a second after the screen opened.
     */
    @Test
    fun aHintThatCannotBeBuiltCostsTheAppNothingButTheHint() {
        phone.startSdk()
        val broken = phone.open(BrokenResourcesActivity::class)
        settle() // throws what the main thread was thrown
        assertNull(hint())
        assertNull(broken.window.decorView.findViewById<View>(R.id.catchdev_shake_hint))

        // And not again and again: a screen that fails is tried three times in a run of the app.
        repeat(5) {
            phone.goHomeAndComeBack()
            settle()
        }
        // The app's other screens are fine, but the three tries are used up.
        phone.open(CafeActivity::class)
        settle()
        assertNull(hint())
    }

    /** The reporter must open whatever becomes of the hint: a shake while a hint shows waits for it to be gone. */
    @Test
    fun theReporterOpensThoughTheScreenWithTheHintIsGoneMeanwhile() {
        phone.startSdk()
        val cafes = phone.open(CafesActivity::class)
        phone.open(CafeActivity::class)
        settle()
        assertNotNull(hint())

        val cafe = phoneFront()
        ShadowChoreographer.setPaused(true) // frames come as the phone's time passes, and not before
        ShadowChoreographer.setFrameDelay(Duration.ofMinutes(10)) // none: the wait ends after its half second
        try {
            CatchDev.presentReporter()
            shadowOf(Looper.getMainLooper()).runOneTask() // the hint is out; the capture waits for two frames
            assertNull("the hint is out, and the picture waits", shadowOf(cafe).peekNextStartedActivity())
            phone.back() // the screen that had the hint is finished meanwhile
            pass(600)
        } finally {
            ShadowChoreographer.reset()
        }
        pass(1_000) // frames again: the picture is taken

        assertNull(hint())
        assertSame(cafes, phoneFront())
        assertEquals(ReporterActivity::class.java.name, shadowOf(cafes).nextStartedActivity?.component?.className)
        // Which screen it was opened over, and has its picture of: the one the report will name.
        assertEquals("the screen in front now, not the one that is gone", cafes.javaClass.simpleName, CatchDev.consumePendingScreenName())
        assertFalse(cafe.javaClass.simpleName == cafes.javaClass.simpleName)
    }

    /** And when no screen is left after the wait, nothing opens, and the next request is not held up. */
    @Test
    fun whenTheOnlyScreenIsGoneAfterTheWaitNoReporterOpensAndTheNextRequestDoes() {
        phone.startSdk()
        val only = Robolectric.buildActivity(CafesActivity::class.java).setup().windowFocusChanged(true)
        settle()
        assertNotNull(hint())

        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMinutes(10)) // none: the wait ends after its half second
        try {
            CatchDev.presentReporter()
            shadowOf(Looper.getMainLooper()).runOneTask()
            only.pause().stop().destroy()
            pass(600)
        } finally {
            ShadowChoreographer.reset()
        }
        pass(20 * 60_000) // frames again, the one that was held back first
        assertNull("nothing opens: there is no screen to open it over", shadowOf(only.get()).nextStartedActivity)

        val next = phone.open(CafeActivity::class)
        CatchDev.presentReporter()
        pass(1_000)
        assertNotNull("the first request gave its turn back", shadowOf(next).nextStartedActivity)
    }

    // MARK: - A hint that can't be taken away tidily

    /** Makes the hint's tidying up throw as it is taken away: the animation it stops has a listener that fails. */
    private fun failToTidyUp(hint: ShakeHintView) {
        val wiggle = ShakeHintView::class.java.getDeclaredField("wiggle").apply { isAccessible = true }
        wiggle.set(
            hint,
            ObjectAnimator.ofFloat(hint, View.ALPHA, 1f, 1f).apply {
                duration = 1_000_000
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) = throw IllegalStateException("cancel failed")
                })
                start()
            },
        )
    }

    /**
     * The reporter takes a picture of the window the hint is in. Whatever goes wrong while the
     * hint is taken away, it is out of that window before the picture.
     */
    @Test
    fun aHintThatFailsAsItIsTakenAwayIsStillOutOfTheWindowBeforeTheReporterOpens() {
        val hint = firstLaunchShowsTheHint()
        val cafes = hint.context as CafesActivity
        failToTidyUp(hint)
        var inTheWindowWhenThePictureMayBeTaken: Boolean? = null

        // As presentReporter does: take the hint away, then go on.
        CatchDev.shakeHint.whenGone {
            inTheWindowWhenThePictureMayBeTaken = cafes.window.decorView.findViewById<View>(R.id.catchdev_shake_hint) != null
        }
        assertNull("out of the window at once", hint.parent)
        pass(600)
        assertEquals(false, inTheWindowWhenThePictureMayBeTaken)

        CatchDev.presentReporter()
        pass(600)
        assertNotNull("and the reporter opens", shadowOf(cafes).nextStartedActivity)
    }

    @Test
    fun aHintThatFailsAsItIsTakenAwayLeavesWithItsScreen() {
        val hint = firstLaunchShowsTheHint()
        failToTidyUp(hint)
        phone.goHomeAndComeBack()
        assertNull(hint.parent)
        assertNull(hint())
    }

    @Test
    fun aHintThatFailsAsItIsTakenAwayLeavesAtTheEndOfItsTime() {
        val hint = firstLaunchShowsTheHint()
        failToTidyUp(hint)
        pass(6_000) // its four seconds, and the slide out
        assertNull(hint.parent)
        assertNull(hint())
    }

    // MARK: - A failure in each of the hint's moments

    /** The app's clock fails from here on: what the hint does next throws. */
    private fun theClockFails() {
        CatchDev.shakeHint.clock = { throw IllegalStateException("the clock failed") }
    }

    /** Had anything reached the main thread, the pass of time in these tests would throw it. */
    @Test
    fun aFailureAsTheHintIsCountedAsShownCostsOnlyTheHint() {
        val hint = firstLaunchShowsTheHint()
        theClockFails()
        pass(1_300) // in place for a second: counted
        assertNull("taken away", hint.parent)
        assertNull(hint())
    }

    @Test
    fun aFailureAsTheHintsTimeIsUpCostsOnlyTheHint() {
        CatchDev.shakeHint.visibleMs = 100 // its time is up before it has been in place for a second
        try {
            phone.startSdk()
            val cafes = phone.open(CafesActivity::class)
            pass(0) // the config is there
            // The clock fails on the main thread, where a hint is counted, and not where what is kept is looked at.
            CatchDev.shakeHint.clock = { if (Looper.myLooper() == Looper.getMainLooper()) throw IllegalStateException("the clock failed") else now }
            var cameUp = false
            (cafes.window.decorView as ViewGroup).setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) {
                    if (child is ShakeHintView) cameUp = true
                }
                override fun onChildViewRemoved(parent: View?, child: View?) {}
            })
            pass(2_000) // it comes up, slides in, and its time is up: counting it fails
            assertTrue("a hint came up", cameUp)

            assertNull(hint())
            assertNull(cafes.window.decorView.findViewById<View>(R.id.catchdev_shake_hint))
            CatchDev.shakeHint.clock = { now }
            CatchDev.shakeHint.awaitIdleForTesting()
            assertNull("it was not counted", ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)
        } finally {
            CatchDev.shakeHint.visibleMs = ShakeHint.VISIBLE_MS
        }
    }

    @Test
    fun aFailureAsTheReporterOpensOverAHintStillOpensTheReporter() {
        val hint = firstLaunchShowsTheHint()
        val cafes = hint.context as CafesActivity
        theClockFails()

        CatchDev.presentReporter()
        pass(600)

        assertNull(hint.parent)
        assertNotNull("the reporter", shadowOf(cafes).nextStartedActivity)
    }

    /** A hint over which the reporter was opened has done what it was there for, however briefly it showed. */
    @Test
    fun aHintTheReporterWasOpenedOverCountsAsShown() {
        firstLaunchShowsTheHint() // under a second ago
        CatchDev.presentReporter()
        pass(600)
        CatchDev.shakeHint.awaitIdleForTesting()
        assertEquals(now, ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt)
    }

    /**
     * Two of the app's screens side by side, both in front as far as Android says: the hint is in
     * the first, and the SDK takes the second to be in front. When the first leaves, its hint goes.
     */
    @Test
    fun aHintInAScreenBesideTheOneInFrontGoesWhenItsScreenLeaves() {
        phone.startSdk()
        val first = Robolectric.buildActivity(CafesActivity::class.java).setup().windowFocusChanged(true)
        settle()
        val hint = checkNotNull(hint())
        assertSame(first.get(), hint.context)
        val second = Robolectric.buildActivity(CafeActivity::class.java).setup().windowFocusChanged(true) // beside it: the first is not paused
        assertSame(second.get(), phoneFront())
        assertNotNull("still up in the first", hint.parent)

        first.pause()

        assertNull(hint.parent)
        assertNull(hint())
        assertSame("the second is in front still", second.get(), phoneFront())
    }

    /**
     * With two of the app's screens side by side, the second comes to the front while the look
     * for the first is still waiting. Its second is counted from when it came to the front.
     */
    @Test
    fun aScreenThatComesToTheFrontBesideAnotherWaitsItsOwnSecond() {
        phone.startSdk()
        Robolectric.buildActivity(CafesActivity::class.java).setup().windowFocusChanged(true)
        CatchDev.shakeHint.awaitIdleForTesting() // the config is kept
        pass(300)
        val second = Robolectric.buildActivity(CafeActivity::class.java).setup().windowFocusChanged(true) // beside it: the first is not paused
        assertSame(second.get(), phoneFront())

        pass(800) // the first's second is long over; this one has been in front for 800 ms

        assertNull("no hint before the screen in front has been there a second", hint())
        pass(300)
        assertSame(second.get(), hint()!!.context)
    }

    /**
     * Reading the hint's file can take long on a slow disk. A hint that was shown and seen while
     * one look was reading it is the hint of this interval: that look shows no second one.
     */
    @Test
    fun aLookThatTookSoLongThatAHintWasSeenMeanwhileShowsNoSecondOne() {
        val main = shadowOf(Looper.getMainLooper())
        val reading = CountDownLatch(1)
        val read = CountDownLatch(1)
        val slow = AtomicBoolean(false)
        fun until(what: String, condition: () -> Boolean) {
            val end = System.nanoTime() + 20_000_000_000
            while (!condition()) {
                check(System.nanoTime() < end) { what }
                main.idle()
                Thread.sleep(5)
            }
        }
        try {
            phone.startSdk()
            val cafes = Robolectric.buildActivity(CafesActivity::class.java).setup().windowFocusChanged(true)
            CatchDev.shakeHint.awaitIdleForTesting() // the config is kept
            pass(0)
            // The next look is held up in the background, having read that no hint was shown yet.
            CatchDev.shakeHint.clock = {
                if (Looper.myLooper() != Looper.getMainLooper() && slow.compareAndSet(true, false)) {
                    reading.countDown()
                    read.await(30, TimeUnit.SECONDS)
                }
                now
            }
            slow.set(true)
            passWithItsWorkHeld(1_000)
            assertTrue("the first look is reading", reading.await(10, TimeUnit.SECONDS))

            // The screen leaves the front and is back: another look, a second later, and its hint.
            cafes.pause().resume()
            passWithItsWorkHeld(1_000)
            until("the second look's hint") { hint() != null }
            passWithItsWorkHeld(ShakeHintView.SLIDE_MS + ShakeHint.SEEN_MS)
            until("it counts as shown") { ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt != null }
            passWithItsWorkHeld(60_000)
            until("it has gone by itself") { hint() == null }
            assertSame("the same screen is in front", cafes.get(), phoneFront())

            read.countDown() // and now the first look has read the file
            CatchDev.shakeHint.awaitIdleForTesting()
            pass(0)

            assertNull("a second hint in the same interval", hint())
        } finally {
            read.countDown()
        }
    }

    /** While a hint shows there is nothing to look for: the file is not read for a second one. */
    @Test
    fun whileAHintShowsNoOtherIsLookedFor() {
        phone.startSdk()
        val cafes = phone.open(CafesActivity::class)
        CatchDev.shakeHint.awaitIdleForTesting() // the config is kept
        pass(0)
        passWithItsWorkHeld(1_000) // the look reads the file
        CatchDev.shakeHint.resumed(cafes) // and before its hint is up, the screen is said to be in front once more
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0)
        checkNotNull(hint()) { "no hint" }
        val readInTheBackground = AtomicInteger()
        CatchDev.shakeHint.clock = {
            if (Looper.myLooper() != Looper.getMainLooper()) readInTheBackground.incrementAndGet()
            now
        }

        pass(900) // the look that the screen coming to the front arranged, with the hint up and not yet counted

        assertNotNull(hint())
        assertEquals("looks at the file while the hint shows", 0, readInTheBackground.get())
    }

    /** The test hook that makes the hint as in a new process takes a look that was waiting with it. */
    @Test
    fun forgettingForATestCallsOffTheLookThatWasWaiting() {
        phone.startSdk()
        val cafes = phone.open(CafesActivity::class)
        CatchDev.shakeHint.awaitIdleForTesting() // the config is kept
        pass(500)

        CatchDev.shakeHint.forgetForTesting()
        CatchDev.shakeHint.started(context)
        CatchDev.shakeHint.resumed(cafes)
        pass(700) // the look from before would be now

        assertNull("a hint from a look that was called off", hint())
        pass(400)
        assertNotNull(hint())
    }

    /**
     * A view that was taken out of its window is on the screen, and in a copy of it, until the
     * window has been drawn again. Frames are not that: an app can hold its window's drawing back
     * (a splash screen kept up, a postponed transition) while frames go by. So the reporter waits
     * for a draw of the window, and for the frame after it, by which the drawing is on the screen.
     */
    @Test
    fun theReporterWaitsForTheWindowToBeDrawnWithoutTheHintAndAFrameMore() {
        val hint = firstLaunchShowsTheHint()
        val window = phoneFront().window.decorView
        pass(1_000)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(100))
        try {
            var wentOn = false
            CatchDev.shakeHint.whenGone { wentOn = true } // as presentReporter does before its picture
            assertNull(hint.parent)

            pass(250) // two frames and more, and the window was not drawn
            assertFalse("after frames with no draw", wentOn)
            assertTrue(CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(phoneFront()))

            window.viewTreeObserver.dispatchOnDraw() // the window is drawn, without the hint
            assertFalse("as it is drawn", wentOn)
            assertTrue("drawn, and not on the screen yet", CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(phoneFront()))
            pass(100) // the frame after
            assertTrue("a frame after the draw", wentOn)
            assertFalse(CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(phoneFront()))
        } finally {
            ShadowChoreographer.reset()
        }
    }

    /** Once the window has been drawn, nothing of the hint's listens to its drawing any more. */
    @Test
    fun theWindowIsNotListenedToOnceItWasDrawnWithoutTheHint() {
        firstLaunchShowsTheHint()
        val window = phoneFront().window.decorView
        pass(1_000)
        val before = drawListeners(window)

        CatchDev.shakeHint.whenGone { }
        assertEquals("listening for the draw", before + 1, drawListeners(window))
        window.viewTreeObserver.dispatchOnDraw()
        pass(50)
        assertEquals("no longer listening", before, drawListeners(window))
    }

    /** And when the wait was given up, the listener stays for the draw that will come, and goes after it. */
    @Test
    fun aWindowDrawnAfterTheWaitWasGivenUpIsNotListenedToAfterThat() {
        firstLaunchShowsTheHint()
        val window = phoneFront().window.decorView
        pass(1_000)
        val before = drawListeners(window)

        CatchDev.shakeHint.whenGone { }
        pass(600) // given up
        assertEquals(before + 1, drawListeners(window))
        window.viewTreeObserver.dispatchOnDraw()
        pass(50)
        assertEquals(before, drawListeners(window))
        assertFalse(CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(phoneFront()))
    }

    /**
     * A window takes no draw listener while it is being drawn. A hint taken away at that moment
     * leaves no mark that nothing would ever take away: the reporter goes on two frames later, and
     * pictures of that window are taken as ever.
     */
    @Test
    fun aHintTakenAwayWhileItsWindowIsDrawnLeavesNoMarkBehind() {
        firstLaunchShowsTheHint()
        val front = phoneFront()
        val window = front.window.decorView
        pass(1_000)
        var wentOn = false
        var refused = false
        val duringTheDraw = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                refused = runCatching { window.viewTreeObserver.addOnDrawListener { } }.isFailure
                CatchDev.shakeHint.whenGone { wentOn = true }
            }
        }
        window.viewTreeObserver.addOnDrawListener(duringTheDraw)
        window.viewTreeObserver.dispatchOnDraw()
        window.viewTreeObserver.removeOnDrawListener(duringTheDraw)

        assertTrue("the window takes no listener while it is drawn", refused)
        assertFalse("no mark", CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(front))
        pass(100)
        assertTrue("the reporter goes on after two frames", wentOn)
    }

    private fun drawListeners(window: View): Int {
        val field = ViewTreeObserver::class.java.getDeclaredField("mOnDrawListeners").apply { isAccessible = true }
        return (field.get(window.viewTreeObserver) as? List<*>)?.size ?: 0
    }

    /**
     * The app holds its window's drawing back, and the reporter is asked for while the hint shows.
     * After half a second the reporter goes on, with the hint still on the screen: its picture is
     * then drawn from the window's views, which the hint is no longer one of, and not copied from
     * the screen. Once the window has been drawn again, a picture is a copy of the screen as ever.
     */
    @Test
    fun aPictureTakenBeforeTheWindowWasDrawnAgainIsDrawnFromItsViews() {
        CatchDev.isScreenshotAttachmentEnabled = true
        firstLaunchShowsTheHint()
        val front = phoneFront()
        pass(1_000)

        CatchDev.presentReporter()
        pass(450)
        assertNull("it waits for a draw", shadowOf(front).nextStartedActivity)
        ScreenshotCapturer.lastCaptureMethod = null
        pass(100) // half a second, and nothing was drawn: nothing is here, unless a test says so
        assertNotNull("it goes on", shadowOf(front).nextStartedActivity)
        assertEquals(ScreenshotCapturer.Method.DRAW_VIEW, ScreenshotCapturer.lastCaptureMethod)
        pass(8_000) // that reporter never came, and its request is over

        // A later reporter, the window still not drawn: from its views again.
        assertTrue(CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(front))
        ScreenshotCapturer.lastCaptureMethod = null
        phone.openTheReporterAndCancel { }
        assertEquals(ScreenshotCapturer.Method.DRAW_VIEW, ScreenshotCapturer.lastCaptureMethod)

        front.window.decorView.viewTreeObserver.dispatchOnDraw()
        pass(50)
        ScreenshotCapturer.lastCaptureMethod = null
        phone.openTheReporterAndCancel { }
        assertEquals("the window was drawn since", ScreenshotCapturer.Method.PIXEL_COPY, ScreenshotCapturer.lastCaptureMethod)
    }

    /** With no hint having shown, the picture is taken as it always was. */
    @Test
    fun withNoHintThePictureIsTakenAsEver() {
        CatchDev.isScreenshotAttachmentEnabled = true
        CatchDev.isShakeHintEnabled = false
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        assertNull(hint())

        ScreenshotCapturer.lastCaptureMethod = null
        phone.openTheReporterAndCancel { }
        assertEquals(ScreenshotCapturer.Method.PIXEL_COPY, ScreenshotCapturer.lastCaptureMethod)
    }

    /** Only the window the hint left: another screen's picture is a copy of the screen. */
    @Test
    fun aPictureOfAnotherScreenThanTheOneTheHintLeftIsTakenAsEver() {
        CatchDev.isScreenshotAttachmentEnabled = true
        firstLaunchShowsTheHint()
        pass(1_000)
        CatchDev.shakeHint.whenGone { }
        pass(600) // given up: the first screen was not drawn again
        assertTrue(CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(phoneFront()))
        val next = phone.open(CafeActivity::class)
        pass(0)

        assertFalse(CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(next))
        ScreenshotCapturer.lastCaptureMethod = null
        phone.openTheReporterAndCancel { }
        assertEquals(ScreenshotCapturer.Method.PIXEL_COPY, ScreenshotCapturer.lastCaptureMethod)
    }

    /**
     * The hint could not be taken out of its window the usual way (the window refused once). It is
     * taken out all the same: the reporter's picture is of this window.
     */
    @Test
    fun aHintItsWindowWouldNotLetGoAtFirstIsTakenOutAllTheSame() {
        val hint = theHintInAPartOfTheWindowThatRefuses(times = 1)
        assertNull("taken out at the second try", hint.parent)
    }

    /** And where it cannot be taken out at all, it is hidden, and the reporter goes on. */
    @Test
    fun aHintItsWindowWillNotLetGoAtAllIsHidden() {
        val hint = theHintInAPartOfTheWindowThatRefuses(times = Int.MAX_VALUE)
        assertEquals(View.GONE, hint.visibility)
    }

    private fun theHintInAPartOfTheWindowThatRefuses(times: Int): View {
        val hint = firstLaunchShowsTheHint()
        val screen = phoneFront()
        pass(1_000)
        var left = times
        val holder = object : FrameLayout(screen) {
            override fun removeView(view: View?) {
                if (left > 0) {
                    left--
                    throw IllegalStateException("not now")
                }
                super.removeView(view)
            }
        }
        val decor = screen.window.decorView as ViewGroup
        decor.removeView(hint)
        holder.addView(hint)
        decor.addView(holder)

        var wentOn = false
        CatchDev.shakeHint.whenGone { wentOn = true }
        pass(600)
        assertTrue("the reporter goes on", wentOn)
        assertNull(hint())
        return hint
    }

    /** Frames stop coming when the display is off. The reporter then opens after half a second all the same. */
    @Test
    fun withNoFramesComingTheReporterGoesOnAfterHalfASecond() {
        firstLaunchShowsTheHint()
        pass(1_000)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMinutes(10))
        try {
            var wentOn = 0
            CatchDev.shakeHint.whenGone { wentOn++ }
            pass(450)
            assertEquals("not yet", 0, wentOn)
            pass(100)
            assertEquals("after half a second", 1, wentOn)
            assertTrue("and the hint may be on the screen still", CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(phoneFront()))
            pass(20 * 60_000) // and the frames, when they come, start nothing a second time
            assertEquals(1, wentOn)
        } finally {
            ShadowChoreographer.reset()
        }
    }

    /** Finding the hint's file can take long on a slow disk. The app's main thread does not wait with it. */
    @Test
    fun theMainThreadDoesNotWaitWhileTheHintsFileIsLookedFor() {
        val looking = CountDownLatch(1)
        val found = CountDownLatch(1)
        val slowDisk = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File {
                looking.countDown()
                found.await(20, TimeUnit.SECONDS)
                return super.getNoBackupFilesDir()
            }
        }
        val settings = ShakeHint.Conditions(
            Configuration("ck_test_key", "http://127.0.0.1:${phone.server.port}"),
            intervalDays = 7,
            appearance = ReporterAppearance.AUTOMATIC,
            reporterOpen = false,
        )
        val hint = ShakeHint({ settings })
        hint.started(slowDisk)
        hint.refresh() // a thread of the hint's goes to find the file
        assertTrue(looking.await(10, TimeUnit.SECONDS))

        // What the main thread calls meanwhile: each takes the hint's lock.
        val calls = thread {
            hint.refresh()
            hint.started(slowDisk)
            hint.forgetForTesting()
        }
        calls.join(5_000)
        val waited = calls.isAlive
        found.countDown()
        calls.join(10_000)
        hint.awaitIdleForTesting()
        assertFalse("the calls waited for the disk", waited)
    }

    /** No answer of a backend's, however wrong, is a config, and none is thrown at the app. */
    @Test
    fun noAnswerThatIsNotAConfigShowsAHint() {
        val answers: List<Pair<String, () -> MockResponse>> = listOf(
            "nested too deep to read" to { MockResponse().setBody("""{"shakeHint":""" + "[".repeat(60_000)) },
            "objects too deep to read" to { MockResponse().setBody("""{"a":""".repeat(10_000) + "1" + "}".repeat(10_000)) },
            "1 MB" to { MockResponse().setBody("""{"shakeHint":{"enabled":true,"x":"""" + "y".repeat(1_000_000) + """"}}""") },
            "enabled as text" to { config(""""enabled":"true"""") },
            "enabled as 1" to { config(""""enabled":1""") },
            "enabled null" to { config(""""enabled":null""") },
            "shakeHint null" to { MockResponse().setBody("""{"shakeHint":null}""") },
            "shakeHint an array" to { MockResponse().setBody("""{"shakeHint":[true]}""") },
            "empty" to { MockResponse().setBody("") },
            "null" to { MockResponse().setBody("null") },
            "a redirect to itself" to {
                MockResponse().setResponseCode(302)
                    .setHeader("Location", "http://127.0.0.1:${phone.server.port}/api/v1/feedback/config?again")
            },
            "204" to { MockResponse().setResponseCode(204) },
            "bytes that are no text" to { MockResponse().setBody(okio.Buffer().write(ByteArray(5_000) { (it * 31).toByte() })) },
        )
        answer = { MockResponse().setResponseCode(500) }
        phone.startSdk()
        phone.open(CafesActivity::class)
        settle()
        for ((name, response) in answers) {
            answer = response
            phone.loseTheActivityAndComeBack {
                CatchDev.stopForTesting()
                ShakeHintStore.file(context).delete()
                phone.startSdk()
            }
            settle()
            assertNull("'$name' shows no hint", hint())
            assertNull("'$name' is kept as no config", ShakeHintStore(ShakeHintStore.file(context)).read().config)
        }
        assertEquals("one request for each launch", answers.size + 1, asked.size)
    }

    // MARK: - Threads and timing

    /** Finding the hint's file reads the disk, and `start` is called on the app's main thread, in `Application.onCreate`. */
    @Test
    fun nothingOfTheHintsReadsTheDiskOnTheThreadThatStartsTheSdk() {
        val askedFrom = CopyOnWriteArrayList<String>()
        val watched = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File {
                askedFrom += Thread.currentThread().name
                return super.getNoBackupFilesDir()
            }
        }
        val settings = ShakeHint.Conditions(
            Configuration("ck_test_key", "http://127.0.0.1:${phone.server.port}"),
            intervalDays = 7,
            appearance = ReporterAppearance.AUTOMATIC,
            reporterOpen = false,
        )
        val hint = ShakeHint({ settings })

        hint.started(watched)
        assertEquals("at start", emptyList<String>(), askedFrom.toList())

        hint.refresh()
        hint.awaitIdleForTesting()
        assertEquals("the config was fetched", 1, asked.size)
        assertTrue("the file was looked for", askedFrom.isNotEmpty())
        assertEquals("and only from the hint's own threads", setOf("catchdev-shake-hint"), askedFrom.toSet())
    }

    @Test
    fun startedTwiceFromOtherThreadsBeforeAnyScreenItAsksOnce() {
        val starts = (1..2).map { thread { phone.startSdk() } }
        starts.forEach { it.join() }
        phone.open(CafesActivity::class)
        settle()
        assertNotNull(hint())
        assertEquals(1, asked.size)
    }

    /**
     * On a slow network the first config arrives when the screen has long been open. The hint
     * then comes at once: its second is counted from the screen, not from the answer.
     */
    @Test
    fun aConfigThatArrivesLateShowsTheHintWithoutAnotherSecond() {
        val arrive = CountDownLatch(1)
        answer = {
            arrive.await(20, TimeUnit.SECONDS)
            config(""""enabled":true""")
        }
        phone.startSdk()
        phone.open(CafesActivity::class)
        passWithItsWorkHeld(12_000) // twelve seconds on the screen, and no answer yet
        assertNull(hint())

        arrive.countDown()
        CatchDev.shakeHint.awaitIdleForTesting() // the answer is in
        pass(0)
        CatchDev.shakeHint.awaitIdleForTesting() // the look at what is kept
        pass(0)

        assertNotNull("with no more of the phone's time gone by", hint())
    }

    /** But a screen that left while the answer was on its way gets none, and neither does the one after it before its second. */
    @Test
    fun aConfigThatArrivesAfterItsScreenLeftShowsNothingThere() {
        val arrive = CountDownLatch(1)
        answer = {
            arrive.await(20, TimeUnit.SECONDS)
            config(""""enabled":true""")
        }
        phone.startSdk()
        val cafes = phone.open(CafesActivity::class)
        passWithItsWorkHeld(5_000)
        phone.open(CafeActivity::class)
        arrive.countDown()
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0)
        CatchDev.shakeHint.awaitIdleForTesting()
        pass(0)

        assertNull("the new screen has not been in front for a second", hint())
        assertNull(cafes.window.decorView.findViewById<View>(R.id.catchdev_shake_hint))
        settle()
        assertSame(phoneFront(), hint()!!.context)
    }

    /**
     * The look at what is kept is on another thread. A screen that left while it was read gets no
     * hint: it is paused, and a hint there would be under the screen that came.
     */
    @Test
    fun aScreenThatLeftWhileTheFileWasReadGetsNoHint() {
        phone.startSdk()
        val cafes = phone.open(CafesActivity::class)
        CatchDev.shakeHint.awaitIdleForTesting() // the config is kept
        pass(1_000) // the second is over: the file is being read
        CatchDev.shakeHint.awaitIdleForTesting() // it was read, and the hint is to be shown on the main thread next

        phone.open(CafeActivity::class) // which this is, and it starts by pausing the screen in front

        assertNull("no hint on the screen that left", cafes.window.decorView.findViewById<View>(R.id.catchdev_shake_hint))
        assertNull(hint())
        settle()
        assertSame("it comes on the screen in front", phoneFront(), hint()!!.context)
    }

    /** Android tells of a screen that is gone without having said it left the front: its hint goes with it. */
    @Test
    fun aScreenDestroyedWithoutAPauseTakesItsHintAndIsNoLongerInFront() {
        phone.startSdk()
        val screen = Robolectric.buildActivity(CafesActivity::class.java).setup().windowFocusChanged(true)
        settle()
        val hint = checkNotNull(hint())
        assertSame(screen.get(), hint.context)

        screen.destroy()

        assertNull(hint.parent)
        assertNull(hint())
        assertNull("and the SDK keeps no screen that is gone", CatchDev.shakeHint.frontForTesting())
    }

    /** `start` again, with another key, while the app is on screen: nothing brings the app to the front again to ask. */
    @Test
    fun anotherKeyStartedWhileTheAppIsOnScreenIsAskedForAtOnce() {
        firstLaunchShowsTheHint()
        assertEquals(listOf("ck_test_key"), asked.map { it.getHeader("x-access-token") })

        phone.startSdk(key = "ck_another_key")
        CatchDev.shakeHint.awaitIdleForTesting()

        assertEquals(listOf("ck_test_key", "ck_another_key"), asked.map { it.getHeader("x-access-token") })
    }

    /**
     * The same, with the app gone from the screen by the time the first key's answer is in: the
     * other key's config is not asked for from the background. It is when the app is back.
     */
    @Test
    fun anotherKeysConfigIsNotAskedForOnceTheAppHasLeftTheScreen() {
        val arrive = CountDownLatch(1)
        answer = {
            arrive.await(20, TimeUnit.SECONDS)
            config(""""enabled":true""")
        }
        phone.startSdk()
        phone.open(CafesActivity::class)
        while (asked.isEmpty()) Thread.sleep(5) // the first key's request is with the backend

        phone.goHomeAndComeBack {
            phone.startSdk(key = "ck_another_key") // in the background, as a push message's receiver might
            arrive.countDown()
            CatchDev.shakeHint.awaitIdleForTesting()
            pass(0)
            assertEquals("asked for in the background", listOf("ck_test_key"), asked.map { it.getHeader("x-access-token") })
        }
        settle()
        assertEquals(listOf("ck_test_key", "ck_another_key"), asked.map { it.getHeader("x-access-token") })
    }

    /**
     * A rotation is not leaving the screen: for a moment no activity is started, and a first
     * request that ends just then is followed by the other key's all the same.
     */
    @Test
    fun anotherKeysConfigIsAskedForWhenTheFirstRequestEndsInARotation() {
        val arrive = CountDownLatch(1)
        answer = {
            arrive.await(20, TimeUnit.SECONDS)
            config(""""enabled":true""")
        }
        phone.startSdk()
        phone.open(CafesActivity::class)
        while (asked.isEmpty()) Thread.sleep(5) // the first key's request is with the backend
        phone.startSdk(key = "ck_another_key")

        phone.rotate {
            // The old activity is stopped and this one not started yet.
            arrive.countDown()
            CatchDev.shakeHint.awaitIdleForTesting()
        }
        pass(0)
        assertEquals(listOf("ck_test_key", "ck_another_key"), asked.map { it.getHeader("x-access-token") })
    }

    /** And when the first key's request is still under way then, the other key's follows it. */
    @Test
    fun anotherKeyStartedWhileTheFirstIsBeingAskedForIsAskedForNext() {
        val arrive = CountDownLatch(1)
        answer = {
            arrive.await(20, TimeUnit.SECONDS)
            config(""""enabled":true""")
        }
        phone.startSdk()
        phone.open(CafesActivity::class)
        while (asked.isEmpty()) Thread.sleep(5) // the first key's request is with the backend

        phone.startSdk(key = "ck_another_key") // one request at a time: this one waits
        assertEquals(1, asked.size)
        arrive.countDown()
        CatchDev.shakeHint.awaitIdleForTesting()

        assertEquals(listOf("ck_test_key", "ck_another_key"), asked.map { it.getHeader("x-access-token") })
        assertNotNull(
            "the config kept is the key's the app runs with",
            ShakeHintStore(ShakeHintStore.file(context)).read().configFor(Configuration("ck_another_key", "http://127.0.0.1:${phone.server.port}").destination),
        )
    }

    /**
     * Someone who uses TalkBack or a switch tells Android they need longer to read and to reach a
     * control (Time to take action). The hint stays that long.
     */
    @Test
    fun someoneWhoNeedsLongerToReachAControlGetsLonger() {
        val accessibility = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(accessibility).setInteractiveUiTimeout(30_000)
        shadowOf(accessibility).setNonInteractiveUiTimeout(30_000)
        val hint = firstLaunchShowsTheHint()

        pass(20_000)
        assertNotNull("still there after twenty seconds", hint.parent)
        pass(11_000)
        assertNull("and gone after its thirty", hint.parent)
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

    /** A hint that was there for its second was seen: it leaves with its screen, and none comes on the next. */
    @Test
    fun aHintThatWasSeenLeavesWithItsScreenAndDoesNotFollowToTheNext() {
        val hint = firstLaunchShowsTheHint()
        val cafes = hint.context
        pass(ShakeHintView.SLIDE_MS + ShakeHint.SEEN_MS) // slid in, and in place for a second
        assertSame("still up", hint, hint())
        assertTrue(countedAsShown())

        phone.open(CafeActivity::class) // the first screen is paused, then stopped

        assertNull(hint())
        assertNull("out of the window of the screen that left", hint.parent)
        settle() // the next screen's look at what is kept
        assertNull("it does not follow to the next screen, within the interval", hint())
        pass(10_000)
        assertNull(hint())
        assertTrue(cafes is CafesActivity)
    }

    /** A hint whose screen left before that second was seen by nobody: it leaves too, and comes up on the next screen. */
    @Test
    fun aHintCutShortLeavesWithItsScreenAndComesUpOnTheNext() {
        val hint = firstLaunchShowsTheHint()
        assertFalse("not in place for its second yet", countedAsShown())

        val cafe = phone.open(CafeActivity::class)

        assertNull(hint())
        assertNull("out of the window of the screen that left", hint.parent)
        settle()
        val next = checkNotNull(hint()) { "no hint on the next screen" }
        assertSame(cafe, next.context)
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
        assertEquals("72 dp wide", 72 * density, params.width.toFloat(), 1f)
        assertTrue("16 dp from the side edges", params.leftMargin >= 16 * density && params.rightMargin >= 16 * density)
        assertTrue("16 dp from the bottom", params.bottomMargin >= 16 * density)
        pass(1_000)
        assertEquals("slid in to its place", 0f, hint.translationX)
    }

    /** In a right-to-left language the end corner is the bottom left, and the tile slides in from the left. */
    @Test
    @Config(qualifiers = "ar-ldrtl")
    fun inARightToLeftLanguageItIsInTheBottomLeftCornerAndSlidesFromTheLeft() {
        // An app whose manifest says android:supportsRtl="true", as nearly every app's does.
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_SUPPORTS_RTL
        phone.startSdk()
        Robolectric.buildActivity(CafesActivity::class.java).setup().windowFocusChanged(true)
        settle()
        val hint = checkNotNull(hint())
        assertEquals(View.LAYOUT_DIRECTION_RTL, hint.layoutDirection)
        pass(1_000)
        val decor = hint.rootView
        assertEquals(0f, hint.translationX)
        assertTrue("in the left half: ${hint.left} of ${decor.width}", hint.right < decor.width / 2)
        val density = hint.resources.displayMetrics.density
        assertEquals("16 dp from the left edge", 16 * density, hint.left.toFloat(), 1f)
        // It goes the way it came: out past the left edge.
        hint.slideOut {}
        pass(1_000)
        assertTrue("out past the left edge: ${hint.translationX}", hint.translationX <= -(hint.right).toFloat())
    }

    /**
     * A navigation bar, a cutout, a keyboard: the hint is 16 dp inside whatever covers the
     * window's edges, and moves when that changes while it shows.
     */
    @Test
    fun itKeepsClearOfWhatCoversTheWindowsEdgesAlsoWhenThatChanges() {
        val hint = firstLaunchShowsTheHint()
        val params = hint.layoutParams as FrameLayout.LayoutParams
        val dp = hint.resources.displayMetrics.density
        fun covered(left: Int, right: Int, bottom: Int) =
            WindowInsets.Builder().setInsets(WindowInsets.Type.systemBars(), Insets.of(left, 0, right, bottom)).build()

        hint.place(covered(left = 0, right = 0, bottom = 96)) // a navigation bar
        assertEquals("16 dp above the bar", 96 + 16 * dp, params.bottomMargin.toFloat(), 1f)
        assertEquals(16 * dp, params.rightMargin.toFloat(), 1f)

        hint.place(covered(left = 0, right = 0, bottom = 900)) // the keyboard comes up
        assertEquals(900 + 16 * dp, params.bottomMargin.toFloat(), 1f)

        hint.place(covered(left = 40, right = 130, bottom = 0)) // on its side: a cutout left, the bar right
        assertEquals(16 * dp, params.bottomMargin.toFloat(), 1f)
        assertEquals(40 + 16 * dp, params.leftMargin.toFloat(), 1f)
        assertEquals(130 + 16 * dp, params.rightMargin.toFloat(), 1f)

        // As Android tells it: the window's views are handed what covers the window now.
        hint.context.let { it as CafesActivity }.window.decorView.dispatchApplyWindowInsets(covered(left = 0, right = 0, bottom = 300))
        assertEquals("told by Android", 300 + 16 * dp, params.bottomMargin.toFloat(), 1f)
    }

    /** What is typed goes on going where it went: the hint can be reached with a keyboard, and takes nothing by itself. */
    @Test
    fun itDoesNotTakeTheFocusFromWhereTheAppHasIt() {
        phone.startSdk()
        lateinit var field: EditText
        val screen = phone.open(CafesActivity::class, inOnCreate = {
            field = EditText(this)
            setContentView(field)
        })
        field.requestFocus()
        assertSame(field, screen.window.decorView.findFocus())
        settle()
        val hint = checkNotNull(hint())

        assertSame("the app's field has the focus still", field, screen.window.decorView.findFocus())
        assertFalse(hint.isFocused)
        assertFalse("and a keyboard can't reach it", hint.isFocusable)
        assertNotSame("Tab from the field passes it by", hint, field.focusSearch(View.FOCUS_FORWARD))
        assertNotSame("so does the D-pad", hint, field.focusSearch(View.FOCUS_DOWN))
        pass(6_000)
        assertSame(field, screen.window.decorView.findFocus())
    }

    // MARK: - How it looks

    /**
     * A screen reader is told "Shake to Report" once, as the hint slides in, and finds nothing to
     * focus or double-tap: a double tap on a node that takes no click is a tap at its middle, which
     * would reach the app's view under the hint (a bottom bar's tab).
     */
    @Test
    fun itSaysShakeToReportOnceAndIsNothingToFocusOrDoubleTap() {
        val accessibility = shadowOf(context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager)
        accessibility.setEnabled(true)
        try {
            val hint = firstLaunchShowsTheHint()
            assertFalse("not in what a screen reader explores", hint.isImportantForAccessibility)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, hint.importantForAccessibility)
            for (child in 0 until hint.childCount) assertFalse(hint.getChildAt(child).isImportantForAccessibility)
            val said = accessibility.sentAccessibilityEvents
                .filter { it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT }
                .map { it.text.joinToString() }
            assertEquals("announced once", listOf("Shake to Report"), said)
        } finally {
            accessibility.setEnabled(false)
        }
    }

    @Test
    fun itIsTextThatSaysShakeToReport() {
        val hint = firstLaunchShowsTheHint()
        val density = hint.resources.displayMetrics.density

        assertEquals(R.id.catchdev_shake_hint, hint.id)
        assertEquals("Shake to Report", hint.contentDescription)
        assertEquals("text, not a button, to a tool that lists every view", TextView::class.java.name, hint.accessibilityClassName)
        assertFalse("not clickable", hint.isClickable || hint.isLongClickable)
        assertFalse("not focusable", hint.isFocusable || hint.isFocusableInTouchMode)
        assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, hint.descendantFocusability)

        val text = hint.getChildAt(1) as TextView
        assertEquals("Shake to Report", text.text)
        assertEquals(13f * hint.resources.displayMetrics.scaledDensity, text.textSize, 0.01f)
        // The words and the picture are not explored apart either.
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, text.importantForAccessibility)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, hint.getChildAt(0).importantForAccessibility)
        assertTrue(hint.getChildAt(0) is ImageView)

        // The tile is the view: its background fills it, with no band around it.
        assertTrue(hint.background is GradientDrawable)
        laidOut(hint)
        hint.draw(Canvas(Bitmap.createBitmap(hint.width, hint.height, Bitmap.Config.ARGB_8888)))
        assertEquals(Rect(0, 0, hint.width, hint.height), hint.background.bounds)
        assertEquals(72 * density, hint.width.toFloat(), 1f)
    }

    /** A square tile: the phone above the words, both in its middle, the words on two lines. */
    @Test
    fun itIsASquareTileWithThePhoneAboveItsWordsOnTwoLines() {
        val hint = firstLaunchShowsTheHint()
        laidOut(hint)
        val (icon, text) = hint.getChildAt(0) as ImageView to hint.getChildAt(1) as TextView
        assertEquals(LinearLayout.VERTICAL, hint.orientation)
        assertTrue("roughly square: ${hint.width} × ${hint.height}", abs(hint.width - hint.height) <= hint.width / 8)
        assertTrue("the phone above the words", icon.bottom <= text.top)
        assertEquals("the phone in the middle", hint.width / 2f, (icon.left + icon.right) / 2f, 1f)
        assertEquals(2, text.maxLines)
        assertEquals(Gravity.CENTER_HORIZONTAL, text.gravity and Gravity.HORIZONTAL_GRAVITY_MASK)
        // Where the words break is measured on a device: ShakeHintOnDeviceTest.
    }

    /**
     * A large font size grows the whole tile, the words, the phone and the tile together, so the
     * words keep their two lines: up to a quarter larger, however large the font, as on iOS.
     */
    @Test
    @Config(fontScale = 1.15f)
    fun aLargerFontGrowsTheTileWithItsWords() {
        val hint = firstLaunchShowsTheHint()
        laidOut(hint)
        val density = hint.resources.displayMetrics.density
        assertEquals(1.15f, hint.growth, 0.01f)
        assertEquals("72 dp × 1.15", 72 * 1.15f * density, hint.width.toFloat(), 1f)
        assertEquals("13 sp × 1.15", 13 * 1.15f * density, (hint.getChildAt(1) as TextView).textSize, 0.5f)
        assertEquals("20 dp × 1.15", 20 * 1.15f * density, hint.getChildAt(0).width.toFloat(), 1f)
        assertTrue("as high as it needs: ${hint.height}", hint.height >= hint.width)
    }

    @Test
    @Config(fontScale = 2f)
    fun theLargestFontGrowsItAQuarterAndNoMore() {
        val hint = firstLaunchShowsTheHint()
        laidOut(hint)
        val density = hint.resources.displayMetrics.density
        assertEquals(1.25f, hint.growth, 0.01f)
        assertEquals("72 dp × 1.25", 90 * density, hint.width.toFloat(), 1f)
        assertEquals("13 sp × 1.25", 16.25f * density, (hint.getChildAt(1) as TextView).textSize, 0.5f)
        assertEquals("20 dp × 1.25", 25 * density, hint.getChildAt(0).width.toFloat(), 1f)
    }

    /** As the window's root view lays it out: at its own width, as high as it needs. */
    private fun laidOut(hint: ShakeHintView) {
        hint.measure(
            View.MeasureSpec.makeMeasureSpec(hint.tileWidthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        hint.layout(0, 0, hint.measuredWidth, hint.measuredHeight)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun onALightScreenItIsDarkWithLightWords() {
        val hint = firstLaunchShowsTheHint()
        assertEquals(0xFF18181B.toInt(), hint.tileColor)
        assertEquals(0xFFFAFAFA.toInt(), hint.contentColor)
        assertEquals("a radius of 14 dp", 14 * hint.resources.displayMetrics.density, hint.cornerRadiusPx)
        assertEquals(hint.contentColor, (hint.getChildAt(1) as TextView).currentTextColor)
        assertEquals("the picture has the words' colour", hint.contentColor, (hint.getChildAt(0) as ImageView).imageTintList!!.defaultColor)
    }

    @Test
    @Config(qualifiers = "night")
    fun onADarkScreenItIsLightWithDarkWords() {
        val hint = firstLaunchShowsTheHint()
        assertEquals(0xFFFAFAFA.toInt(), hint.tileColor)
        assertEquals(0xFF18181B.toInt(), hint.contentColor)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun anAppThatSaysItIsDarkGetsTheDarkScreensHint() {
        CatchDev.reporterAppearance = ReporterAppearance.DARK
        val hint = firstLaunchShowsTheHint()
        assertEquals(0xFFFAFAFA.toInt(), hint.tileColor)
    }

    @Test
    @Config(qualifiers = "night")
    fun theDashboardsColoursAndRadiusAreUsed() {
        answer = { config(""""enabled":true,"cornerRadius":6,"backgroundColor":"#1D4ED8","textColor":"#FEF3C7"""") }
        val hint = firstLaunchShowsTheHint()
        assertEquals(0xFF1D4ED8.toInt(), hint.tileColor)
        assertEquals(0xFFFEF3C7.toInt(), hint.contentColor)
        assertEquals(6 * hint.resources.displayMetrics.density, hint.cornerRadiusPx)
        assertEquals(hint.contentColor, (hint.getChildAt(1) as TextView).currentTextColor)
        assertEquals(hint.contentColor, (hint.getChildAt(0) as ImageView).imageTintList!!.defaultColor)
        val tile = hint.background as GradientDrawable
        assertEquals(hint.tileColor, tile.color!!.defaultColor)
        assertEquals(hint.cornerRadiusPx, tile.cornerRadius)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun oneColourAloneFromTheBackendIsTheHintsOwnTwo() {
        answer = { config(""""enabled":true,"backgroundColor":"teal","textColor":"#FEF3C7"""") }
        val hint = firstLaunchShowsTheHint()
        assertEquals("a colour that is no colour is the hint's own", 0xFF18181B.toInt(), hint.tileColor)
        assertEquals("and so is the one beside it: they are a pair", 0xFFFAFAFA.toInt(), hint.contentColor)
    }

    @Test
    fun theDashboardsLargestRadiusIsKeptAndAnyLargerIsHalfTheTile() {
        answer = { config(""""enabled":true,"cornerRadius":24""") }
        val hint = firstLaunchShowsTheHint()
        assertEquals("the dashboard's 24: nearly round", 24 * hint.resources.displayMetrics.density, hint.cornerRadiusPx)
        val round = ShakeHintView(hint.context, ShakeHintConfig(enabled = true, cornerRadiusDp = 60f), dark = false)
        assertEquals("a circle at most", round.tileWidthPx / 2f, round.cornerRadiusPx)
    }

    @Test
    fun aLabelTooLongForTheWindowEndsInAnEllipsis() {
        val hint = firstLaunchShowsTheHint()
        val text = hint.getChildAt(1) as TextView
        assertEquals("two lines at most", 2, text.maxLines)
        assertEquals(TextUtils.TruncateAt.END, text.ellipsize)
    }

    /** A screen whose app gives the hint's string a text of its own, as an app's `strings.xml` does. */
    class OwnWordsActivity : HostActivity() {
        @Suppress("DEPRECATION")
        override fun getResources(): Resources {
            val real = super.getResources()
            return object : Resources(real.assets, real.displayMetrics, real.configuration) {
                override fun getText(id: Int): CharSequence =
                    if (id == R.string.catchdev_shake_hint) OWN_WORDS else super.getText(id)
            }
        }
    }

    /**
     * An app replaces the words by giving the string `catchdev_shake_hint` in its own resources:
     * the hint says them, to the eye and to a screen reader.
     */
    @Test
    fun theWordsAreTheStringTheAppGivesIt() {
        phone.startSdk()
        phone.open(OwnWordsActivity::class)
        settle()
        val hint = checkNotNull(hint())
        assertEquals(OWN_WORDS, (hint.getChildAt(1) as TextView).text.toString())
        assertEquals(OWN_WORDS, hint.contentDescription)
    }

    /** The README's example of an app's own words is the one the device test measures in the tile. */
    @Test
    fun theReadmesExampleIsTheWordsTheDeviceTestMeasures() {
        val readme = File("../README.md").takeIf { it.exists() } ?: File("README.md")
        assertTrue(
            "the README's example is \"Shake for help\", which ShakeHintOnDeviceTest.theReadmesExampleOfOwnWordsFitsTheTile measures",
            readme.readText().contains("<string name=\"catchdev_shake_hint\">Shake for help</string>"),
        )
    }

    // MARK: - A tap, and the screenshot

    /**
     * The hint is a notice. A tap where it is reaches the app's view under it, as if it were not
     * there: here the last tab of a bottom bar, under the hint's middle. Nothing opens.
     */
    @Test
    fun aTapOnTheHintReachesTheViewUnderItAndOpensNothing() {
        var tabClicks = 0
        phone.startSdk()
        val cafes = phone.open(CafesActivity::class, inOnCreate = {
            // The whole screen, so whatever the hint's place, it is over this.
            setContentView(View(this).apply { setOnClickListener { tabClicks++ } })
        })
        settle()
        val hint = checkNotNull(hint()) { "no hint" }
        pass(1_000) // slid in

        tapTheMiddleOf(hint)
        pass(500)

        assertEquals("the app's view took the tap", 1, tabClicks)
        assertNull("no reporter", shadowOf(cafes).nextStartedActivity)
        assertSame("the hint stays its time", hint, hint())
        hint.performClick() // what an accessibility service's click would ask of it
        pass(500)
        assertNull("still no reporter", shadowOf(cafes).nextStartedActivity)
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

    /** Whether a hint has counted as shown: it is written down when it has. */
    private fun countedAsShown(): Boolean {
        CatchDev.shakeHint.awaitIdleForTesting()
        return ShakeHintStore(ShakeHintStore.file(context)).read().lastShownAt != null
    }

    private fun phoneFront() = CatchDev.shakeHint.frontForTesting()!!

    private fun hint(): ShakeHintView? = CatchDev.shakeHint.viewForTesting()

    /** A finger down and up on the middle of [view], given to its window as Android gives it. */
    private fun tapTheMiddleOf(view: View) {
        val at = IntArray(2)
        view.getLocationInWindow(at)
        val x = at[0] + view.width / 2f
        val y = at[1] + view.height / 2f
        assertTrue("the hint has a size", view.width > 0 && view.height > 0)
        val window = view.rootView
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            window.dispatchTouchEvent(event)
            event.recycle()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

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

    /**
     * Let [ms] of the phone's time pass on the main thread, with the hint's background threads
     * kept in step: the clock stops at each thing that is due, that is run, and what it started in
     * the background is waited for, with what that posted back, before the clock moves on.
     *
     * Robolectric's own `idleFor` moves the clock to the end first and runs what is due then, and
     * waits for no other thread. A hint that a look in the background asks for was then shown, or
     * was not yet, as the two threads happened to run: a test that passed on a quiet machine
     * failed on a busy one.
     */
    private fun pass(ms: Long) {
        val main = shadowOf(Looper.getMainLooper())
        val end = SystemClock.uptimeMillis() + ms
        while (true) {
            do {
                CatchDev.shakeHint.awaitIdleForTesting()
                main.idle()
            } while (!CatchDev.shakeHint.isIdleForTesting())
            val now = SystemClock.uptimeMillis()
            val next = main.nextScheduledTaskTime.toMillis()
            // Nothing more is due in time; or what is due can't run (a window waiting for its frame holds it back).
            if (now >= end || next == 0L || next > end || next <= now) break
            main.idleFor(next - now, TimeUnit.MILLISECONDS)
        }
        val left = end - SystemClock.uptimeMillis()
        if (left > 0) passWithItsWorkHeld(left)
        do {
            CatchDev.shakeHint.awaitIdleForTesting()
            main.idle()
        } while (!CatchDev.shakeHint.isIdleForTesting())
    }

    /** As [pass], for a test that is holding the hint's background work up: nothing is waited for. */
    private fun passWithItsWorkHeld(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
}
