package dev.catchdev

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.NumberPicker
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.FailureHandler
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.replaceText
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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.equalTo
import org.json.JSONArray
import org.json.JSONObject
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
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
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
        // The "Shake to Report" hint has tests of its own (ShakeHintOnDeviceTest). With it on, the
        // SDK asks this server for the hint's config as a screen opens, and that request would take
        // the answer a test here queues for its report.
        CatchDev.isShakeHintEnabled = false
        CatchDev.start(context, "test-key", server.url("/").toString().trimEnd('/'))
        // Hermetic launches: a report left queued by an earlier test would otherwise flush into
        // this test's MockWebServer (the outbox is durable across the whole app process).
        CatchDev.clearOutboxForTesting()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() } // one test shuts it down itself
        CatchDev.isShakeHintEnabled = true
        CatchDev.isContactFieldEnabled = false // reset the global toggles between tests
        CatchDev.areas = CatchDev.DEFAULT_AREAS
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

    /**
     * The device's own Back does the same, pressed for real: the key event goes through the
     * window as a person's would, not through a call to the reporter.
     */
    @Test
    fun theBackKeyLeavesTheSendingScreenOnceTheReportIsSaved() {
        val heard = listenForOutcomes()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_slow\"}").setHeadersDelay(3, TimeUnit.SECONDS),
        )
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.message").perform(typeText("Slow link, and Back"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            val close = "catchdev.reporter.sending.close"
            awaitOnActivity(scenario) { it.window.decorView.findViewWithTag<View>(close)?.visibility == View.VISIBLE }
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            assertFinishes(scenario)

            awaitOutcomes(heard, 1)
            assertEquals("the delivery finished without its screen", Triple(true, "fb_slow", null), heard.single())
        }
    }

    /**
     * Until the report is saved, Back is refused: a send that could not be saved (here the
     * queue's directory is a file, so nothing can be written) runs from memory, and this screen
     * is the only one left to say how it ended. Pressed for real.
     *
     * On Android 16 this test APK's targetSdk (36) turns predictive back on, as it is for every
     * app that targets 36: `onBackPressed` never runs and Back goes to the reporter's
     * `OnBackInvokedCallback`, which is what refuses it there. Below Android 13, and on 13 to 15
     * here (no `enableOnBackInvokedCallback` in the manifest), `onBackPressed` refuses it.
     */
    @Test
    fun theBackKeyIsRefusedWhileASendThatCouldNotBeSavedIsInFlight() {
        val heard = listenForOutcomes()
        val root = FeedbackOutbox.defaultDirectory(ApplicationProvider.getApplicationContext())
        root.deleteRecursively()
        root.parentFile!!.mkdirs()
        root.writeText("a file where the queue's directory should be") // every enqueue now fails
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_unsaved\"}").setHeadersDelay(4, TimeUnit.SECONDS),
            )
            ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
                tag("catchdev.reporter.message").perform(typeText("Nowhere to save this"), closeSoftKeyboard())
                tag("catchdev.reporter.send").perform(click())

                // Through the Activity, not Espresso: the sending screen's spinner keeps the main
                // thread busy. The request reaching the server means the send is past the save.
                awaitOnActivity(scenario) { it.window.decorView.findViewWithTag<View>("catchdev.reporter.sending") != null }
                assertNotNull("the report never reached the server", server.takeRequest(5, TimeUnit.SECONDS))
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                SystemClock.sleep(500) // a Back that got through would be finishing the reporter by now

                assertEquals("Back closed the screen of a send that was not saved", Lifecycle.State.RESUMED, scenario.state)
                scenario.onActivity { activity ->
                    assertTrue("still sending", activity.window.decorView.findViewWithTag<View>("catchdev.reporter.sending") != null)
                    assertEquals(
                        "Close is offered only once the report is saved",
                        View.INVISIBLE,
                        activity.window.decorView.findViewWithTag<View>("catchdev.reporter.sending.close").visibility,
                    )
                }

                // The answer arrives and the screen says how the send ended.
                val done = "catchdev.reporter.success.done"
                awaitOnActivity(scenario, timeoutMs = 15_000) { it.window.decorView.findViewWithTag<View>(done)?.isShown == true }
                awaitOutcomes(heard, 1)
                assertEquals(Triple(true, "fb_unsaved", null), heard.single())
                tag(done).perform(click())
                assertFinishes(scenario)
            }
        } finally {
            root.delete()
        }
    }

    /**
     * Back with words typed asks before it throws them away, pressed for real. On Android 16 this
     * goes through the reporter's `OnBackInvokedCallback` (predictive back is on for an app that
     * targets 36), below that through `onBackPressed`.
     */
    @Test
    fun theBackKeyWithWordsTypedAsksBeforeDiscardingThem() {
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            // replaceText, not typeText: with the keyboard up, the first Back would only close it.
            tag("catchdev.reporter.message").perform(replaceText("Half a report"))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

            onView(withText("Discard this report?")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("Keep editing")).inRoot(isDialog()).perform(click())
            assertEquals("Keep editing left the reporter open", Lifecycle.State.RESUMED, scenario.state)
            tag("catchdev.reporter.message").check(matches(withText("Half a report")))

            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            onView(withText("Discard")).inRoot(isDialog()).perform(click())
            assertFinishes(scenario)
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        }
    }

    /** With nothing typed there is nothing to ask about: Back closes the reporter. */
    @Test
    fun theBackKeyWithNothingTypedClosesTheReporter() {
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.message").check(matches(isDisplayed()))
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            assertFinishes(scenario)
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

    /**
     * The tools are Screenshot and Attach. There is no Record: until 0.2.2 a Record tool sat
     * beside them and could only say "Screen recording is coming to the Android SDK", a button
     * that did nothing in the host's app. The two left share the row.
     */
    @Test
    fun theToolsAreScreenshotAndAttachWithNoRecord() {
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.tool.screenshot").perform(scrollTo()).check(matches(isDisplayed()))
            tag("catchdev.reporter.tool.attach").perform(scrollTo()).check(matches(isDisplayed()))
            tag("catchdev.reporter.tool.record").check(doesNotExist())
            onView(withText("Record")).check(doesNotExist())
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                val screenshot = decor.findViewWithTag<View>("catchdev.reporter.tool.screenshot")
                val attach = decor.findViewWithTag<View>("catchdev.reporter.tool.attach")
                assertTrue("the tools share one row", screenshot.parent === attach.parent)
                assertEquals("the row holds the two tools and nothing else", 2, (screenshot.parent as ViewGroup).childCount)
                assertEquals("each takes half the row", screenshot.width, attach.width)
            }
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

    // MARK: - When a send does not succeed

    /**
     * The backend is there and failing. That is not for the user to sort out: the reporter says
     * the report is saved, the host hears nothing yet, and the next time the app comes to the
     * foreground the same report goes out.
     */
    @Test
    fun aServerErrorSavesTheReportAndTheNextForegroundDeliversIt() {
        val heard = listenForOutcomes()
        server.enqueue(MockResponse().setResponseCode(503))
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.message").perform(typeText("The server is having a bad day"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            waitForTag("catchdev.reporter.queued.done")
            onView(withText("Saved for later")).check(matches(isDisplayed()))
            // It says which it was: this device is online or it is not, and only one is true.
            val why = if (deviceIsOnline()) {
                "We couldn’t reach the server just now — we’ll retry automatically."
            } else {
                "You’re offline — we’ll send it when you’re back online."
            }
            onView(withText(why)).check(matches(isDisplayed()))
            tag("catchdev.reporter.queued.done").perform(click())
            assertFinishes(scenario)
        }
        val refused = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(refused)
        assertEquals("one report waiting on the device", 1, queuedReports().size)
        assertEquals("saved is neither delivered nor failed", emptyList<Any>(), heard.toList())

        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_later\"}"))
        ActivityScenario.launch(CaptureHostActivity::class.java).use {
            awaitOutcomes(heard, 1)
            assertEquals(Triple(true, "fb_later", null), heard.single())
        }
        val delivered = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(delivered)
        assertEquals(
            "the retry is the same report, so the backend can tell",
            field(refused!!.body.readUtf8(), "reportId"),
            field(delivered!!.body.readUtf8(), "reportId"),
        )
        assertEquals(0, queuedReports().size)
    }

    /** No server at all, as with no network: Send still ends well, with the report on the device. */
    @Test
    fun withNoServerToReachSendEndsAsSavedForLater() {
        server.shutdown()
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.message").perform(typeText("Sent from a tunnel"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            waitForTag("catchdev.reporter.queued.done", timeoutMs = 30_000)
            onView(withText("Saved for later")).check(matches(isDisplayed()))
            val saved = queuedReports().single()
            assertTrue(File(saved, FeedbackOutbox.REPORT).readText().contains("Sent from a tunnel"))
        }
    }

    /**
     * A key the backend refuses is the developer's mistake, and final: the user is told so, in
     * the words the docs quote, and keeps the reporter and what they typed. Sending again is
     * the same report, not a second one.
     */
    @Test
    fun aRejectedKeyShowsTheSetupMessageAndSendingAgainIsTheSameReport() {
        val heard = listenForOutcomes()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_second_try\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.message").perform(typeText("Is this thing on"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            waitForDialogText("Feedback isn’t set up correctly for this app. Please contact the developer.")
            onView(withText("Couldn’t send report")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("OK")).inRoot(isDialog()).perform(click())
            tag("catchdev.reporter.message").check(matches(isDisplayed())).check(matches(withText("Is this thing on")))
            tag("catchdev.reporter.sending").check(doesNotExist())

            awaitOutcomes(heard, 1)
            val (success, feedbackId, error) = heard.single()
            assertTrue("the host hears a failure", !success)
            assertNull(feedbackId)
            assertEquals(401, (error as? CatchDevError.Server)?.status)
            assertEquals("a refused report is not kept to be retried", 0, queuedReports().size)

            tag("catchdev.reporter.send").perform(click())
            waitForTag("catchdev.reporter.success.done")
            val first = server.takeRequest(5, TimeUnit.SECONDS)
            val second = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(second)
            assertEquals(field(first!!.body.readUtf8(), "reportId"), field(second!!.body.readUtf8(), "reportId"))
        }
    }

    /** Any other final refusal (here a 400) has no advice to give, and says so plainly. */
    @Test
    fun aReportTheServerRefusesSaysSomethingWentWrong() {
        server.enqueue(MockResponse().setResponseCode(400))
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.message").perform(typeText("Refused"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            waitForDialogText("Something went wrong. Please try again.")
            onView(withText("Couldn’t send report")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("OK")).inRoot(isDialog()).perform(click())
            tag("catchdev.reporter.message").check(matches(isDisplayed())).check(matches(withText("Refused")))
        }
    }

    // MARK: - What the user took out, and what the host put in

    /**
     * The ✕ on the screenshot means "don't send this". After it, Send asks for no upload and the
     * report lists no attachment.
     */
    @Test
    fun aScreenshotTheUserRemovedIsNeitherUploadedNorListed() {
        CatchDev.setPendingScreenshotForTesting(
            Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) },
        )
        // Two answers though one request is expected: a second request is then counted below,
        // where it would otherwise wait for an answer that never comes.
        repeat(2) { server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_text_only\"}")) }
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.attachment.remove.0").perform(scrollTo(), click())
            tag("catchdev.reporter.attachment.0").check(doesNotExist())
            tag("catchdev.reporter.message").perform(scrollTo(), typeText("Without the picture"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            waitForTag("catchdev.reporter.success.done")
            assertEquals("the report and nothing else: no upload was asked for", 1, server.requestCount)
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertEquals("/api/v1/feedback/report", request!!.path)
            assertNull(field(request.body.readUtf8(), "attachments"))
        }
    }

    /** `CatchDev.areas`: the host's own list, in its order, without its blank entries. */
    @Test
    fun theHostsOwnAreasAreOfferedInItsOrderAndTheChosenOneIsSent() {
        CatchDev.areas = listOf("Checkout", " ", "Search", "")
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_area\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.area").perform(scrollTo(), click())
            dialogTag("catchdev.reporter.area.wheel").check { view, notFound ->
                if (view == null) throw notFound
                assertEquals(listOf("None", "Checkout", "Search"), (view as NumberPicker).displayedValues.toList())
            }
            spinAreaWheelTo(2)
            dialogTag("catchdev.reporter.area.done").perform(click())
            tag("catchdev.reporter.area").check(matches(withText("Search")))

            tag("catchdev.reporter.message").perform(scrollTo(), typeText("Results are out of order"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            assertEquals("Search", field(request!!.body.readUtf8(), "area"))
        }
    }

    // MARK: - Attaching a file

    /**
     * An empty file can't be attached: the backend refuses an upload of 0 bytes. Chosen in the
     * system picker, it is left out. A file with something in it, chosen the same way just after,
     * becomes a card and goes up with the report, so what was refused is the emptiness, not the
     * way the file came in. (The reporter also says "That file is empty." in a toast. From
     * Android 11 the system draws toasts where Espresso can't look, so `AttachingAFileTest`, on
     * the JVM, reads that.)
     */
    @Test
    fun anEmptyFileFromThePickerIsLeftOutAndNothingIsUploadedForIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val empty = TestDocuments.add(context, "empty.txt", "text/plain", ByteArray(0))
        val log = "E/Checkout: payment sheet failed to open\n".toByteArray()
        val logDocument = TestDocuments.add(context, "crash-log.txt", "text/plain", log)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/v1/feedback/upload-url" ->
                        MockResponse().setBody("{\"uploadUrl\":\"http://127.0.0.1:${server.port}/upload/log\",\"key\":\"feedback/uploads/log.txt\"}")
                    "/upload/log" -> MockResponse()
                    "/api/v1/feedback/report" -> MockResponse().setBody("{\"id\":\"fb_with_log\",\"attachments\":1}")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        ActivityScenario.launch(ReporterActivity::class.java).use {
            chooseInThePicker(empty)
            waitForNoTag("catchdev.reporter.attachment.loading.0") // read, and refused
            tag("catchdev.reporter.attachment.0").check(doesNotExist())

            chooseInThePicker(logDocument)
            waitForTag("catchdev.reporter.attachment.0")
            tag("catchdev.reporter.attachment.1").check(doesNotExist())

            tag("catchdev.reporter.message").perform(scrollTo(), typeText("The log is attached"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())
            waitForTag("catchdev.reporter.success.done")
        }
        val mint = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("/api/v1/feedback/upload-url", mint!!.path)
        assertEquals("one upload, for the file with something in it", log.size.toLong(), JSONObject(mint.body.readUtf8()).getLong("size"))
        assertEquals("/upload/log", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        val report = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("/api/v1/feedback/report", report!!.path)
        val listed = JSONArray(field(report.body.readUtf8(), "attachments"))
        assertEquals(1, listed.length())
        assertEquals("crash-log.txt", listed.getJSONObject(0).getString("filename"))
        assertEquals("nothing else was sent", 3, server.requestCount)
    }

    @Test
    fun anEmptyAreaListLeavesTheAreaFieldOut() {
        CatchDev.areas = emptyList()
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_no_area\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.area").check(doesNotExist())

            tag("catchdev.reporter.message").perform(typeText("Nothing to choose from"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            assertNull(field(request!!.body.readUtf8(), "area"))
        }
    }

    // MARK: - Helpers

    private fun tag(value: String) = onView(withTagValue(equalTo(value as Any)))

    /**
     * Tap Attach and answer as the system picker does once [document] is chosen. The picker is
     * another app's screen, so the platform's activity monitor takes the reporter's request: the
     * picker never opens, and [document] comes back as its result.
     */
    private fun chooseInThePicker(document: Uri) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val picker = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("*/*")
        }
        val chosen = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(document))
        val monitor = instrumentation.addMonitor(picker, chosen, true)
        try {
            tag("catchdev.reporter.tool.attach").perform(scrollTo(), click())
            instrumentation.waitForIdleSync()
            assertEquals("the reporter asked the picker for a document", 1, monitor.hits)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    /** Waits for the view to be gone, as a file's loading card is once the file has been read. */
    private fun waitForNoTag(value: String, timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                tag(value).withFailureHandler(FailureHandler { error, _ -> throw error }).check(doesNotExist())
                return
            } catch (_: Throwable) {
                Thread.sleep(100)
            }
        }
        tag(value).check(doesNotExist())
    }

    /** (success, feedbackId, error) as handed to the host's listener, in the order it heard them. */
    private fun listenForOutcomes(): CopyOnWriteArrayList<Triple<Boolean, String?, Throwable?>> {
        val heard = CopyOnWriteArrayList<Triple<Boolean, String?, Throwable?>>()
        CatchDev.setOnFeedbackSentListener { success, feedbackId, error -> heard += Triple(success, feedbackId, error) }
        return heard
    }

    private fun awaitOutcomes(heard: List<*>, count: Int, timeoutMs: Long = 15_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (heard.size < count && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals("what the host's listener heard: $heard", count, heard.size)
    }

    /** One text field of a multipart report, or null when the report has no such field. */
    private fun field(body: String, name: String): String? {
        val marker = "name=\"$name\"\r\n\r\n"
        if (!body.contains(marker)) return null
        return body.substringAfter(marker).substringBefore("\r\n")
    }

    /** The reports waiting on the device, as the folders the outbox keeps them in. */
    private fun queuedReports(): List<File> =
        FeedbackOutbox.defaultDirectory(ApplicationProvider.getApplicationContext())
            .listFiles { folder -> File(folder, FeedbackOutbox.REPORT).isFile }
            .orEmpty()
            .toList()

    private fun deviceIsOnline(): Boolean {
        val manager = ApplicationProvider.getApplicationContext<Context>().getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return false
        return manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    /** The failure dialogs come up from a background thread's answer, so wait for them. */
    private fun waitForDialogText(text: String, timeoutMs: Long = 15_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                // Quietly: Espresso otherwise saves the view hierarchy for each look that fails.
                onView(withText(text)).inRoot(isDialog())
                    .withFailureHandler(FailureHandler { error, _ -> throw error })
                    .check(matches(isDisplayed()))
                return
            } catch (_: Throwable) {
                Thread.sleep(100)
            }
        }
        onView(withText(text)).inRoot(isDialog()).check(matches(isDisplayed()))
    }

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
