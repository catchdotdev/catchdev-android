package dev.catchdev

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import android.widget.NumberPicker
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.FailureHandler
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.ViewInteraction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.Matcher
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The key flows through the real reporter to a real Catch backend, the way a person goes through
 * them: from a host screen, type a note, tap Send with the keyboard still up, see how it ended.
 * What the backend stored is checked afterwards, from outside.
 *
 * Skipped unless the run is given a backend as instrumentation arguments: `catchE2eEndpoint`,
 * `catchE2eKey` and optionally `catchE2eRun`, a base id. Each flow names its own run in the
 * report's message and metadata: the base id and a suffix. The monorepo's SDK e2e job starts a
 * local backend, forwards its ports with `adb reverse`, runs this class, then runs the check
 * each test names in the `check:` comment above it against what the backend stored.
 *
 * The offline queue takes two launches of the app, so its two halves run only when asked for,
 * each in an instrumentation run of its own: `catchE2eStep=queue` while the backend is down,
 * then `catchE2eStep=deliver` once it is back. The first of the two has to leave the test app
 * installed (`-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true`), or the saved
 * report is uninstalled with it.
 */
@RunWith(AndroidJUnit4::class)
class RealBackendTest {
    /** (success, feedbackId, error) as handed to the host's listener. */
    private val heard = CopyOnWriteArrayList<Triple<Boolean, String?, Throwable?>>()

    private lateinit var context: Context
    private lateinit var endpoint: String
    private lateinit var key: String
    private lateinit var baseRun: String

    /** Which half of the offline flow this run was asked for; empty for the flows that need the backend up. */
    private lateinit var step: String

    @Before
    fun setUp() {
        val args = InstrumentationRegistry.getArguments()
        endpoint = args.getString("catchE2eEndpoint").orEmpty()
        key = args.getString("catchE2eKey").orEmpty()
        assumeTrue("no backend given (catchE2eEndpoint, catchE2eKey)", endpoint.isNotEmpty() && key.isNotEmpty())
        baseRun = args.getString("catchE2eRun")?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        step = args.getString("catchE2eStep").orEmpty()
        context = ApplicationProvider.getApplicationContext()
        CatchDev.setOnFeedbackSentListener { success, feedbackId, error -> heard += Triple(success, feedbackId, error) }
    }

    @After
    fun tearDown() {
        CatchDev.setOnFeedbackSentListener(null)
        CatchDev.isContactFieldEnabled = false
        CatchDev.shakeHint.visibleMs = ShakeHint.VISIBLE_MS
    }

    // check: android <run>-default <sdk version> type=feedback severity=- area=- email=- traceId~="^[0-9a-f]{32}$"
    @Test
    fun sendsAReportToARealBackend() {
        assumeStep("")
        val run = "$baseRun-default"
        startAfresh(key, run)

        reportFromAHostScreen {
            tag("catchdev.reporter.message")
                .perform(click(), typeText("SDK e2e $run: a report from the Android test app"))
            tag("catchdev.reporter.send").perform(click())
            // The send runs off the main thread, where Espresso doesn't wait for it.
            waitUntilShown(withText("Report sent"), 90_000)

            // The host hears of it once, with the id the person is shown.
            awaitOutcomes(1)
            val (success, feedbackId, error) = heard.single()
            assertTrue("the listener said the report was delivered", success)
            assertNull(error)
            onView(withText(checkNotNull(feedbackId) { "the listener got no id" })).check(matches(isDisplayed()))
            // Everything that could still deliver has had its turn: there is no second call.
            CatchDev.flushOutbox()
            settle()
            assertEquals("the listener is told once per report", 1, heard.size)
        }
    }

    // The one flow whose screen the app has named, as an app that shows them all in one activity does.
    // check: android <run>-bug <sdk version> type=bug severity=annoying area=Payments email=reporter@example.test screenName=Checkout meta.catchdev.breadcrumbs~=Checkout traceId~="^[0-9a-f]{32}$"
    @Test
    fun sendsABugReportWithItsSeverityAreaAndContactEmail() {
        assumeStep("")
        val run = "$baseRun-bug"
        CatchDev.isContactFieldEnabled = true
        startAfresh(key, run)

        reportFromAHostScreen(named = "Checkout") {
            tag("catchdev.reporter.tab.bug").perform(click())
            tag("catchdev.reporter.severity.annoying").perform(click())
            tag("catchdev.reporter.area").perform(scrollTo(), click())
            spinAreaWheelTo(2) // rows = [None, Login, Payments, Performance, Other]
            dialogTag("catchdev.reporter.area.done").perform(click())
            tag("catchdev.reporter.contact").perform(scrollTo(), click(), typeText("reporter@example.test"))
            tag("catchdev.reporter.message")
                .perform(scrollTo(), click(), typeText("SDK e2e $run: the Pay button does nothing"))
            assertTheKeyboardIsUp()
            tag("catchdev.reporter.send").perform(click())
            waitUntilShown(withText("Report sent"), 90_000)
        }
    }

    /**
     * The "Shake to Report" hint with the config the backend itself serves for this app
     * (`GET /api/v1/feedback/config`), on a device that has none yet: the hint comes up over the
     * host screen, the reporter is opened while it shows (as a shake does: the hint itself takes
     * no tap), and the report sent from there is like any other, with a screenshot of the screen
     * that has no hint in it to hide.
     *
     * It expects the backend to have the hint on for an app nobody has changed the settings of.
     */
    // check: android <run>-hint <sdk version> type=feedback severity=- area=- email=- traceId~="^[0-9a-f]{32}$"
    @Test
    fun theHintComesUpWithTheBackendsConfigAndAReportOpenedOverItIsSent() {
        assumeStep("")
        val run = "$baseRun-hint"
        // As on a first launch: no config on the device, and the hint never shown.
        CatchDev.stopForTesting()
        ShakeHintStore.file(context).delete()
        CatchDev.shakeHint.visibleMs = 120_000 // still up when the reporter is opened, on a busy machine
        startAfresh(key, run)

        ActivityScenario.launch(CaptureHostActivity::class.java).use { scenario ->
            val deadline = SystemClock.uptimeMillis() + 60_000
            var hint: View? = null
            while (hint == null && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { hint = it.window.decorView.findViewById(R.id.catchdev_shake_hint) }
                if (hint == null) SystemClock.sleep(100)
            }
            val shown = checkNotNull(hint) {
                "no hint came up: the backend did not answer GET /api/v1/feedback/config with shakeHint.enabled true"
            }
            assertEquals("the config was kept, with shakeHint.enabled", true, ShakeHintStore(ShakeHintStore.file(context)).read().config?.enabled)
            // Slid in, as it is when someone sees it and shakes.
            waitUntil(15_000) { _ ->
                var there = false
                scenario.onActivity { there = shown.translationX == 0f && shown.isLaidOut }
                assertTrue("the hint slid in", there)
            }

            CatchDev.presentReporter() // what a shake does

            waitUntilShown(tagged("catchdev.reporter.message"), 30_000)
            try {
                tag("catchdev.reporter.attachment.0").failing(quiet = true)
                    .check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            } catch (error: Throwable) {
                throw AssertionError("the reporter opened without a screenshot of the host screen: the capture failed", error)
            }
            tag("catchdev.reporter.message")
                .perform(click(), typeText("SDK e2e $run: opened while the Shake to Report hint showed"))
            tag("catchdev.reporter.send").perform(click())
            waitUntilShown(withText("Report sent"), 90_000)

            awaitOutcomes(1)
            val (success, _, error) = heard.single()
            assertTrue("the listener said the report was delivered", success)
            assertNull(error)
        }
    }

    /**
     * A key the backend doesn't know. Its 401 is final: the person is told the app is set up
     * wrongly, in the words the docs quote, and the reporter stays open with what they typed.
     */
    // check: absent <run>-wrong-key
    @Test
    fun aWrongAccessKeyShowsTheSetupMessageAndKeepsTheReporterOpen() {
        assumeStep("")
        val run = "$baseRun-wrong-key"
        startAfresh("0".repeat(32), run)

        reportFromAHostScreen {
            tag("catchdev.reporter.message")
                .perform(click(), typeText("SDK e2e $run: sent with a key the backend does not know"))
            tag("catchdev.reporter.send").perform(click())

            val setUpWrongly = withText("Feedback isn’t set up correctly for this app. Please contact the developer.")
            waitUntil(90_000) { quiet -> onView(setUpWrongly).inRoot(isDialog()).failing(quiet).check(matches(isDisplayed())) }
            onView(withText("Couldn’t send report")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("OK")).inRoot(isDialog()).perform(click())

            // Still open, nothing lost, and no "sending" or "sent" screen over it.
            tag("catchdev.reporter.message").check(matches(isDisplayed())).check(matches(withText(containsString(run))))
            tag("catchdev.reporter.sending").check(doesNotExist())
            tag("catchdev.reporter.success").check(doesNotExist())

            awaitOutcomes(1)
            val (success, feedbackId, error) = heard.single()
            assertTrue("the listener heard a failure", !success)
            assertNull(feedbackId)
            assertEquals(401, (error as? CatchDevError.Server)?.status)
            // A rejected report is not kept to be sent again.
            assertEquals(emptyList<File>(), queuedReports())
        }
    }

    /**
     * The first half of the offline flow, run while the backend is down: Send ends as "Saved for
     * later", and the report with its screenshot is on the device. Nothing may clear it after
     * this: the next launch ([theNextLaunchDeliversTheSavedReportOnce]) has to find it.
     */
    @Test
    fun aReportSentWhileTheBackendIsDownIsSavedOnTheDevice() {
        assumeStep("queue")
        val run = "$baseRun-offline"
        startAfresh(key, run)

        reportFromAHostScreen {
            tag("catchdev.reporter.message")
                .perform(click(), typeText("SDK e2e $run: sent while the backend was down"))
            tag("catchdev.reporter.send").perform(click())

            waitUntilShown(withText("Saved for later"), 90_000)
            tag("catchdev.reporter.queued.done").check(matches(isDisplayed()))

            val saved = queuedReports().single()
            assertTrue(File(saved, FeedbackOutbox.REPORT).readText().contains(run))
            val screenshot = File(saved, "${FeedbackOutbox.BLOBS}/0.bin")
            assertTrue("the screenshot's bytes are saved with it", screenshot.length() > 1_000)
            // Saved is neither delivered nor failed, so the host has heard nothing yet.
            settle()
            assertEquals(emptyList<Triple<Boolean, String?, Throwable?>>(), heard.toList())

            tag("catchdev.reporter.queued.done").perform(click())
        }
    }

    /**
     * The second half, in a new launch of the app with the backend back: starting the SDK with
     * the same key and endpoint, and nothing else, delivers what the earlier launch saved.
     * Delivered once: the job's check of what was stored fails on a second copy.
     */
    // check: android <run>-offline <sdk version> traceId~="^[0-9a-f]{32}$"
    @Test
    fun theNextLaunchDeliversTheSavedReportOnce() {
        assumeStep("deliver")
        val run = "$baseRun-offline"
        val saved = queuedReports()
        assertEquals(
            "one report saved by the earlier launch (catchE2eStep=queue, with the test app left installed)",
            1,
            saved.size,
        )
        val report = FeedbackReport.fromJson(JSONObject(File(saved.single(), FeedbackOutbox.REPORT).readText()))!!
        assertTrue(report.message.contains(run))
        // It was written by another launch of the app: every launch has its own session id.
        assertNotEquals(SessionInfo.sessionId, report.sessionId)

        CatchDev.start(context, key, endpoint)

        awaitOutcomes(1, timeoutMs = 90_000)
        val (success, feedbackId, error) = heard.single()
        assertTrue("the listener said the saved report was delivered", success)
        assertTrue("with the backend's id for it", !feedbackId.isNullOrBlank())
        assertNull(error)
        assertEquals("nothing is left to send", emptyList<File>(), queuedReports())

        // Another launch has nothing to deliver, and says nothing.
        CatchDev.start(context, key, endpoint)
        settle()
        assertEquals("the listener is told once per report", 1, heard.size)
    }

    // MARK: - Helpers

    private fun assumeStep(wanted: String) {
        assumeTrue(
            if (wanted.isEmpty()) "not part of catchE2eStep=$step" else "runs only with catchE2eStep=$wanted",
            step == wanted,
        )
    }

    /**
     * Start the SDK as the e2e job expects every report to be marked, with nothing queued from
     * an earlier test or run. The queue is emptied before `start`, whose first act is to send it.
     */
    private fun startAfresh(apiKey: String, run: String) {
        FeedbackOutbox.purge(context)
        CatchDev.start(context, apiKey, endpoint)
        CatchDev.clearOutboxForTesting()
        CatchDev.setUser("e2e-user", null)
        CatchDev.setMetadata(mapOf("e2eRun" to run))
        CatchDev.setEnvironment("e2e")
    }

    /**
     * Open the reporter over a host app's screen, so the report carries a real screenshot and
     * screen name, as one from a customer's app would, then go through [flow] in it. The screen
     * goes by what the app calls it ([named]), or else by its activity.
     */
    private fun reportFromAHostScreen(named: String? = null, flow: () -> Unit) {
        ActivityScenario.launch(CaptureHostActivity::class.java).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync() // the host has drawn
            if (named != null) CatchDev.setScreen(named)
            CatchDev.presentReporter()
            waitUntilShown(tagged("catchdev.reporter.message"), 30_000)
            // The check afterwards wants the screenshot. Say so here if the capture failed
            // (the emulator's GPU readback times out on a very busy machine), not there.
            try {
                tag("catchdev.reporter.attachment.0").failing(quiet = true)
                    .check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            } catch (error: Throwable) {
                throw AssertionError("the reporter opened without a screenshot of the host screen: the capture failed", error)
            }
            flow()
        }
    }

    /** The reports waiting on the device, as the folders the outbox keeps them in. */
    private fun queuedReports(): List<File> =
        FeedbackOutbox.defaultDirectory(context)
            .listFiles { folder -> File(folder, FeedbackOutbox.REPORT).isFile }
            .orEmpty()
            .toList()

    /** Let every flush queued so far finish, and the main thread deliver what they posted. */
    private fun settle() {
        CatchDev.awaitOutboxIdleForTesting()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun awaitOutcomes(count: Int, timeoutMs: Long = 30_000) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (heard.size < count && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        assertEquals("what the host's listener heard: $heard", count, heard.size)
    }

    /** Send is tapped with the keyboard up, where Android 15 used to leave it covered. */
    private fun assertTheKeyboardIsUp() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return // no way to ask before Android 11
        waitUntil(10_000) { quiet ->
            tag("catchdev.reporter.message").failing(quiet).check { view, notFound ->
                if (view == null) throw notFound
                assertTrue("the soft keyboard is up", view.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true)
            }
        }
    }

    private fun tagged(value: String): Matcher<View> = withTagValue(equalTo(value as Any))

    private fun tag(value: String) = onView(tagged(value))

    /** The area picker is a dialog, so its views are in a root of their own. */
    private fun dialogTag(value: String) = onView(tagged(value)).inRoot(isDialog())

    /** Espresso has no gesture for a [NumberPicker] wheel, so set the row. Row 0 is "None". */
    private fun spinAreaWheelTo(row: Int) {
        dialogTag("catchdev.reporter.area.wheel").perform(object : ViewAction {
            override fun getConstraints(): Matcher<View> = isAssignableFrom(NumberPicker::class.java)
            override fun getDescription() = "set the area wheel to row $row"
            override fun perform(uiController: UiController, view: View) {
                (view as NumberPicker).value = row
                uiController.loopMainThreadUntilIdle()
            }
        })
    }

    private fun waitUntilShown(matcher: Matcher<View>, timeoutMs: Long) =
        waitUntil(timeoutMs) { quiet -> onView(matcher).failing(quiet).check(matches(isDisplayed())) }

    /**
     * Try [look] until it passes. A look that is going to be repeated fails quietly: Espresso
     * otherwise writes the view hierarchy and a screenshot to the device for every failure,
     * which takes seconds each. The last one fails the way Espresso does, with all of that.
     */
    private fun waitUntil(timeoutMs: Long, look: (quiet: Boolean) -> Unit) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                look(true)
                return
            } catch (error: Throwable) {
                SystemClock.sleep(250)
            }
        }
        look(false)
    }

    private fun ViewInteraction.failing(quiet: Boolean) =
        if (quiet) withFailureHandler(FailureHandler { error, _ -> throw error }) else this
}
