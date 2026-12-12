package dev.catchdev

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Sending report…" must not be a trap. An upload can take minutes on a weak link, and the
 * screen used to offer no way out for the whole of it: no button, and Back ignored.
 *
 * Once the report is in the outbox the screen may be left — the outbox delivers it either way.
 * Until then it may not: a send that could not be saved has only this screen to say how it ended.
 *
 * The backend here takes the report and then holds its answer until the test lets it go.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReporterSendingTest {
    /** (success, feedbackId, error) as handed to the host's listener. */
    private val heard = CopyOnWriteArrayList<Triple<Boolean, String?, Throwable?>>()

    /** Counted down when the test lets the backend answer. */
    private val answer = CountDownLatch(1)

    private lateinit var server: MockWebServer
    private lateinit var context: Context
    private lateinit var reporter: ActivityController<ReporterActivity>

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                answer.await(20, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_slow\"}")
            }
        }
        server.start()
        context = ApplicationProvider.getApplicationContext()
        CatchDev.stopForTesting()
        CatchDev.start(context, "k", "http://127.0.0.1:${server.port}")
        CatchDev.awaitOutboxIdleForTesting()
        CatchDev.setOnFeedbackSentListener { success, feedbackId, error -> heard += Triple(success, feedbackId, error) }
    }

    @After
    fun tearDown() {
        answer.countDown()
        runCatching { reporter.pause().stop().destroy() }
        CatchDev.setOnFeedbackSentListener(null)
        CatchDev.reset()
        CatchDev.stopForTesting()
        runCatching { server.shutdown() }
    }

    @Test
    fun theSendingScreenOffersAWayOutOnceTheReportIsSaved() {
        val activity = openReporterAndSend("Stuck behind a slow upload")

        val close = awaitVisible(activity, "catchdev.reporter.sending.close")
        assertEquals(View.VISIBLE, tagged<View>(activity, "catchdev.reporter.sending.hint").visibility)
        assertFalse("still on the sending screen: the backend has not answered", activity.isFinishing)

        close.performClick()
        assertTrue(activity.isFinishing)

        // The delivery goes on without the screen, and the host still hears how it ended.
        answer.countDown()
        awaitListener(1)
        assertEquals(Triple(true, "fb_slow", null), heard.single())
        assertTrue(server.takeRequest().body.readUtf8().contains("name=\"message\"\r\n\r\nStuck behind a slow upload"))
    }

    @Test
    fun backLeavesTheSendingScreenOnceTheReportIsSaved() {
        val activity = openReporterAndSend("Back should work too")
        awaitVisible(activity, "catchdev.reporter.sending.close")

        @Suppress("DEPRECATION")
        activity.onBackPressed()

        assertTrue(activity.isFinishing)
    }

    /** Once the report is sent nothing is a draft, and Back closes the reporter as the system does it. */
    @Test
    fun backIsNotHeldOnceTheReportIsSent() {
        answer.countDown()
        val activity = openReporterAndSend("Sent and done")
        awaitVisible(activity, "catchdev.reporter.success.done")
        assertFalse(activity.holdsBack)
    }

    /**
     * With nowhere to save the report (the disk refuses it), the send runs from memory. Leaving
     * would abandon it with nothing to retry from and nobody to tell, so the screen stays — for
     * a bounded time now, since every request has its timeouts — and then shows how it ended.
     */
    @Test
    fun aSendThatCouldNotBeSavedKeepsItsScreenUntilItEnds() {
        val root = FeedbackOutbox.defaultDirectory(context)
        root.deleteRecursively()
        root.parentFile!!.mkdirs()
        root.writeText("a file where the outbox directory should be") // every enqueue now fails

        val activity = openReporterAndSend("Nothing on disk to finish this")

        repeat(20) { // give a "saved" every chance to arrive: it must not
            idle()
            Thread.sleep(25)
        }
        assertEquals(View.INVISIBLE, tagged<View>(activity, "catchdev.reporter.sending.close").visibility)
        @Suppress("DEPRECATION")
        activity.onBackPressed()
        assertFalse(activity.isFinishing)

        answer.countDown()
        awaitVisible(activity, "catchdev.reporter.success.done").performClick()
        assertTrue(activity.isFinishing)
    }

    /**
     * The backend refuses a message over 5,000 characters with a 400, and a 400 deletes the
     * report. The description stops there, so what the user sees in it is what arrives.
     */
    @Test
    fun theDescriptionStopsAtWhatTheBackendTakes() {
        answer.countDown() // no need to hold this one
        val activity = openReporterAndSend("x".repeat(6_000))
        assertEquals(5_000, tagged<EditText>(activity, "catchdev.reporter.message").text.length)

        awaitVisible(activity, "catchdev.reporter.success.done")
        assertTrue(server.takeRequest().body.readUtf8().contains("name=\"message\"\r\n\r\n" + "x".repeat(5_000) + "\r\n"))
    }

    // MARK: - Helpers

    private fun openReporterAndSend(message: String): ReporterActivity {
        reporter = Robolectric.buildActivity(ReporterActivity::class.java).setup()
        val activity = reporter.get()
        tagged<EditText>(activity, "catchdev.reporter.message").setText(message)
        tagged<View>(activity, "catchdev.reporter.send").performClick()
        assertNotNull("the sending screen is up", activity.window.decorView.findViewWithTag<View>("catchdev.reporter.sending"))
        return activity
    }

    private fun <T : View> tagged(activity: ReporterActivity, tag: String): T =
        activity.window.decorView.findViewWithTag(tag) ?: throw AssertionError("no view tagged $tag")

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The reporter hears from its background threads on the main looper, which a test has to turn. */
    private fun awaitVisible(activity: ReporterActivity, tag: String): View {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            val view = activity.window.decorView.findViewWithTag<View>(tag)
            if (view != null && view.visibility == View.VISIBLE) return view
            Thread.sleep(25)
        }
        throw AssertionError("$tag never became visible")
    }

    private fun awaitListener(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && heard.size < count) {
            idle()
            Thread.sleep(25)
        }
        idle()
        assertEquals("the listener never fired", count, heard.size)
    }
}
