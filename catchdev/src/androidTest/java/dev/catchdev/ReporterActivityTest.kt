package dev.catchdev

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.NumberPicker
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matcher
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.equalTo
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end UI tests for the redesigned reporter (Espresso + a real local MockWebServer),
 * mirroring the iOS XCUITest interaction suite. The new reporter is built programmatically,
 * so views are found by their `tag` (the `catchdev.reporter.*` accessibility ids).
 */
@RunWith(AndroidJUnit4::class)
class ReporterActivityTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        CatchDev.start(context, "test-key", server.url("/").toString().trimEnd('/'))
        // Hermetic launches: a report left queued by an earlier test would otherwise flush into
        // this test's MockWebServer (the outbox is durable across the whole app process).
        CatchDev.clearOutboxForTesting()
    }

    @After
    fun tearDown() {
        server.shutdown()
        CatchDev.isContactFieldEnabled = false // reset the global toggle between tests
        CatchDev.setOnFeedbackSentListener(null)
    }

    @Test
    fun submitSendsReportWithDefaultsAndShowsSuccess() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_test\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.message").perform(typeText("Login is broken on this screen"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            assertEquals("/api/v1/feedback/report", request!!.path)
            assertEquals("test-key", request.getHeader("x-access-token"))
            val body = request.body.readUtf8()
            assertTrue(body.contains("name=\"message\"\r\n\r\nLogin is broken on this screen"))
            assertTrue(body.contains("name=\"type\"\r\n\r\nfeedback"))
            assertTrue(body.contains("name=\"sdk\"\r\n\r\ncatchdev-android"))
            assertTrue(body.contains("catchdev.sessionId"))

            // Success overlay appears; Done dismisses the reporter.
            waitForTag("catchdev.reporter.success.done")
            tag("catchdev.reporter.success.done").perform(click())
            assertFinishes(scenario)
        }
    }

    @Test
    fun bugTabSendsBugTypeWithSeverity() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_bug\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.tab.bug").perform(click())
            tag("catchdev.reporter.severity.blocks").perform(click())
            tag("catchdev.reporter.message").perform(typeText("Crash on launch"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            val body = request!!.body.readUtf8()
            assertTrue(body.contains("name=\"type\"\r\n\r\nbug"))
            assertTrue(body.contains("name=\"severity\"\r\n\r\nblocks"))
        }
    }

    /**
     * "Sending report…" is not a trap. On a slow link — here the backend takes three seconds to
     * answer — the screen offers Close as soon as the report is saved on the device, and the
     * delivery finishes without it.
     */
    @Test
    fun sendingCanBeClosedOnceTheReportIsSavedAndTheReportStillArrives() {
        val finished = CountDownLatch(1)
        val outcome = AtomicReference<Triple<Boolean, String?, Throwable?>>()
        CatchDev.setOnFeedbackSentListener { success, feedbackId, error ->
            outcome.set(Triple(success, feedbackId, error))
            finished.countDown()
        }
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_slow\"}").setHeadersDelay(3, TimeUnit.SECONDS),
        )
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.message").perform(typeText("Slow link"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            // Through the Activity rather than Espresso from here: Espresso waits for an idle
            // main thread, and the sending screen's spinner never lets it be idle.
            val close = "catchdev.reporter.sending.close"
            awaitOnActivity(scenario) { it.window.decorView.findViewWithTag<View>(close)?.visibility == View.VISIBLE }
            scenario.onActivity { it.window.decorView.findViewWithTag<View>(close).performClick() }
            assertFinishes(scenario)

            assertTrue("the delivery finished without its screen", finished.await(15, TimeUnit.SECONDS))
            assertEquals(Triple(true, "fb_slow", null), outcome.get())
            val request = server.takeRequest(1, TimeUnit.SECONDS)
            assertNotNull(request)
            assertTrue(request!!.body.readUtf8().contains("name=\"message\"\r\n\r\nSlow link"))
        }
    }

    @Test
    fun cancelDismissesWithoutSubmitting() {
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.cancel").perform(click())
            assertFinishes(scenario)
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        }
    }

    @Test
    fun emptyMessageStaysOpen() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.send").perform(click())
            tag("catchdev.reporter.message").check(matches(isDisplayed()))
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        }
    }

    @Test
    fun selectAreaUpdatesTheButton() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.area").perform(scrollTo(), click())
            // rows = [None, Login, Payments, Performance, Other] -> 2 is Payments.
            spinAreaWheelTo(2)
            dialogTag("catchdev.reporter.area.done").perform(click())
            tag("catchdev.reporter.area").check(matches(withText(containsString("Payments"))))
        }
    }

    @Test
    fun areaCancelKeepsThePreviousValue() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.area").perform(scrollTo(), click())
            spinAreaWheelTo(2) // Payments
            dialogTag("catchdev.reporter.area.done").perform(click())

            // Spinning the wheel and then cancelling must NOT commit the new row.
            tag("catchdev.reporter.area").perform(scrollTo(), click())
            spinAreaWheelTo(3) // Performance
            dialogTag("catchdev.reporter.area.cancel").perform(click())

            tag("catchdev.reporter.area").check(matches(withText(containsString("Payments"))))
        }
    }

    @Test
    fun areaNoneRowClearsTheSelection() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.area").perform(scrollTo(), click())
            spinAreaWheelTo(2) // Payments
            dialogTag("catchdev.reporter.area.done").perform(click())
            tag("catchdev.reporter.area").check(matches(withText(containsString("Payments"))))

            // Area is optional: row 0 ("None") is how a wheel expresses "no selection".
            tag("catchdev.reporter.area").perform(scrollTo(), click())
            spinAreaWheelTo(0)
            dialogTag("catchdev.reporter.area.done").perform(click())

            tag("catchdev.reporter.area").check(matches(withText(containsString("Choose an area"))))
        }
    }

    @Test
    fun reportIncludesSilentDiagnostics() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"x\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.message").perform(typeText("hello"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            val body = request!!.body.readUtf8()
            // Diagnostics are attached automatically now (no toggle UI): device, timezone, session.
            assertTrue(body.contains("name=\"message\""))
            assertTrue("device is attached silently", body.contains("name=\"device\""))
            assertTrue("timezone is attached silently", body.contains("name=\"timezone\""))
            assertTrue("session id is attached silently", body.contains("catchdev.sessionId"))
        }
    }

    /**
     * The pencil on the thumbnail marks up a screenshot that is ALREADY attached. Tapping the
     * image works too, but nothing advertises that, so the button is the discoverable path.
     */
    @Test
    fun editButtonOnThumbnailOpensAnnotate() {
        CatchDev.setPendingScreenshotForTesting(
            Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) },
        )
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.attachment.edit.0").perform(scrollTo(), click())
            waitForTag("catchdev.annotate.done")
            tag("catchdev.annotate.done").perform(click())
            waitForTag("catchdev.reporter.message")
        }
    }

    @Test
    fun screenshotIsAttachedAndAnnotateRoundTrips() {
        CatchDev.setPendingScreenshotForTesting(
            Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) },
        )
        ActivityScenario.launch(ReporterActivity::class.java).use {
            // Tapping Screenshot opens the annotate screen only when a screenshot is attached.
            tag("catchdev.reporter.tool.screenshot").perform(scrollTo(), click())
            waitForTag("catchdev.annotate.done")
            tag("catchdev.annotate.done").perform(click())
            waitForTag("catchdev.reporter.message")
        }
    }

    /**
     * The Screenshot tool after the user REMOVED the screenshot. It opens the annotator on the
     * screen we captured, so Done has to RE-ADD it as an attachment — `onActivityResult` used to
     * be able to mutate an existing attachment only, so the markup the user had just drawn was
     * silently thrown away. (The iOS twin re-seeds the same way.)
     */
    @Test
    fun screenshotToolReAddsTheScreenshotAfterItWasRemoved() {
        CatchDev.setPendingScreenshotForTesting(
            Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) },
        )
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.attachment.remove.0").perform(scrollTo(), click())
            tag("catchdev.reporter.attachment.0").check(doesNotExist())

            tag("catchdev.reporter.tool.screenshot").perform(scrollTo(), click())
            waitForTag("catchdev.annotate.done")
            tag("catchdev.annotate.done").perform(click())

            // Done re-attaches it instead of discarding the annotated image.
            waitForTag("catchdev.reporter.attachment.0")
        }
    }

    @Test
    fun recordShowsComingSoonDialogAndKeepsReporterOpen() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.tool.record").perform(scrollTo(), click())
            // Android recording is deferred → a clear "coming soon" dialog, NOT a broken/dismissed screen.
            onView(withText(containsString("coming to the Android SDK")))
                .inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("OK")).inRoot(isDialog()).perform(click())
            // The reporter stays open + interactive.
            tag("catchdev.reporter.message").check(matches(isDisplayed()))
        }
    }

    @Test
    fun contactFieldIsHiddenByDefaultAndShownWhenEnabled() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.contact").check(doesNotExist())
        }
        CatchDev.isContactFieldEnabled = true
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.contact").perform(scrollTo()).check(matches(isDisplayed()))
        }
    }

    /**
     * Regression: Android 15 draws an app that targets SDK 35 edge to edge, and then
     * adjustResize no longer lifts the content, so the keyboard covered Send. The reporter now
     * applies the keyboard and system bars itself from Android 11, which this checks.
     */
    @Test
    fun sendStaysAboveTheKeyboardAndContentBelowTheStatusBar() {
        assumeTrue("edge to edge starts at Android 11", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.message").perform(click(), typeText("Typing a note"))
            var shown = false
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (!shown && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity {
                    shown = it.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
                }
                if (!shown) SystemClock.sleep(100)
            }
            assertTrue("the soft keyboard never showed", shown)
            // Let the keyboard's animation and the relayout finish.
            SystemClock.sleep(1_000)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                val insets = decor.rootWindowInsets
                val keyboardTop = decor.height - insets.getInsets(WindowInsets.Type.ime()).bottom
                val send = decor.findViewWithTag<View>("catchdev.reporter.send")
                val sendAt = IntArray(2).also { send.getLocationInWindow(it) }
                assertTrue(
                    "Send (bottom ${sendAt[1] + send.height}) is under the keyboard (top $keyboardTop)",
                    sendAt[1] + send.height <= keyboardTop,
                )
                val statusBar = insets.getInsets(WindowInsets.Type.statusBars()).top
                val content = (activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup).getChildAt(0)
                val contentAt = IntArray(2).also { content.getLocationInWindow(it) }
                assertTrue(
                    "the reporter (top ${contentAt[1]}) is under the status bar (bottom $statusBar)",
                    contentAt[1] >= statusBar,
                )
            }
        }
    }

    // MARK: - Helpers

    private fun tag(value: String) = onView(withTagValue(equalTo(value as Any)))

    /**
     * The area picker is a bottom-anchored [android.app.Dialog], so its views live in a dialog
     * root, not the Activity's. `isPlatformPopup()` only ever matches a PopupWindow decor view.
     */
    private fun dialogTag(value: String) =
        onView(withTagValue(equalTo(value as Any))).inRoot(isDialog())

    /**
     * Espresso has no gesture for a [NumberPicker] wheel — a swipe lands on an arbitrary row —
     * so set the value directly. Row 0 is the synthetic "None".
     */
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

    private fun waitForTag(value: String, timeoutMs: Long = 5000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                tag(value).check(matches(isDisplayed()))
                return
            } catch (_: Throwable) {
                Thread.sleep(100)
            }
        }
        tag(value).check(matches(isDisplayed()))
    }

    /** Poll the reporter on its own thread until [condition] holds. */
    private fun awaitOnActivity(
        scenario: ActivityScenario<ReporterActivity>,
        timeoutMs: Long = 5000,
        condition: (ReporterActivity) -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var met = false
        while (!met && System.currentTimeMillis() < deadline) {
            scenario.onActivity { met = condition(it) }
            if (!met) Thread.sleep(50)
        }
        assertTrue("the reporter never got there", met)
    }

    private fun assertFinishes(scenario: ActivityScenario<ReporterActivity>) {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            if (scenario.state == Lifecycle.State.DESTROYED) return
            Thread.sleep(100)
        }
        fail("Reporter did not dismiss")
    }
}
