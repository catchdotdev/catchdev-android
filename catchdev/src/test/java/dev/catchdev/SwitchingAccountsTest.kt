package dev.catchdev

import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The public side of "a queued report belongs to the key it was queued under": what a host app
 * sees when it calls `CatchDev.start` again with another key, calls `CatchDev.reset()` at
 * sign-out, or passes an endpoint that is not https. The outbox's own rules are covered in
 * [OutboxDestinationTest]; these go through `CatchDev` the way an app does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SwitchingAccountsTest {
    @get:Rule
    val phone = Phone()

    class MainActivity : HostActivity()

    /** (success, feedbackId, error) as handed to the host's listener, in order. */
    private val heard = CopyOnWriteArrayList<Triple<Boolean, String?, Throwable?>>()

    private lateinit var server: MockWebServer
    private lateinit var context: Context

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        context = ApplicationProvider.getApplicationContext()
        CatchDev.stopForTesting() // every test starts from an app that has not called start()
        CatchDev.setOnFeedbackSentListener { success, feedbackId, error -> heard += Triple(success, feedbackId, error) }
    }

    @After
    fun tearDown() {
        CatchDev.setOnFeedbackSentListener(null)
        CatchDev.isNetworkCaptureEnabled = false
        CatchDev.reset()
        CatchDev.stopForTesting()
        runCatching { server.shutdown() }
    }

    // MARK: - Another key

    @Test
    fun aReportQueuedUnderOneAccountWaitsForThatAccount() {
        start("ck_account_a")
        server.enqueue(MockResponse().setResponseCode(503)) // the send fails for now: queued
        assertEquals(OutboxDelivery.Outcome.Queued, submit("written under account A"))
        assertEquals(1, server.requestCount)

        // Another account signs in, and the app starts the SDK with that account's key.
        start("ck_account_b") // start() flushes the queue...
        CatchDev.flushOutbox() // ...and so does every reconnect and every return to the foreground
        CatchDev.awaitOutboxIdleForTesting()

        assertEquals("account A's report was not sent with account B's key", 1, server.requestCount)
        assertEquals(1, outbox().count())
        idle()
        assertTrue("and it has no outcome yet: it is still waiting", heard.isEmpty())

        // Back on account A, it goes out, with A's key.
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_a\"}"))
        start("ck_account_a")
        awaitListener(1)

        assertEquals(Triple(true, "fb_a", null), heard.single())
        server.takeRequest() // the attempt that failed
        val delivered = server.takeRequest()
        assertEquals("ck_account_a", delivered.getHeader("x-access-token"))
        assertTrue(delivered.body.readUtf8().contains("name=\"message\"\r\n\r\nwritten under account A"))
        assertEquals(0, outbox().count())
    }

    // MARK: - reset()

    @Test
    fun resetDeletesWhatIsQueuedAndForgetsTheUser() {
        start("ck_account_a")
        CatchDev.setUser("user-1", "first@example.com")
        CatchDev.setMetadata(mapOf("cartId" to "42"))
        CatchDev.isNetworkCaptureEnabled = true
        CatchDev.recordFailedRequest("GET", "https://api.example.com/orders/1", 500)
        phone.open(MainActivity::class) { CatchDev.setScreen("Orders of the first user") }
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(OutboxDelivery.Outcome.Queued, submit("the first user's report"))
        assertEquals(1, outbox().count())

        CatchDev.reset() // the first user signs out

        assertEquals("nothing of theirs is left on the device", 0, outbox().count())
        assertFalse(FeedbackOutbox.defaultDirectory(context).exists())
        CatchDev.flushOutbox()
        CatchDev.awaitOutboxIdleForTesting()
        assertEquals("and nothing of theirs is sent afterwards", 1, server.requestCount)
        idle()
        assertTrue("deleted on request is not a failed delivery: the listener hears nothing", heard.isEmpty())

        // The SDK is still started, and the next person's report carries none of it.
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_2\"}"))
        assertEquals(OutboxDelivery.Outcome.Delivered("fb_2"), submit("the second user's report"))
        server.takeRequest() // the first user's failed attempt
        val request = server.takeRequest()
        assertEquals("ck_account_a", request.getHeader("x-access-token"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("the second user's report"))
        for (theirs in listOf("first@example.com", "user-1", "cartId", "Orders of the first user", "orders/1", "the first user's report")) {
            assertFalse("\"$theirs\" went out with the next user's report", body.contains(theirs))
        }
    }

    /**
     * The session id is the one thing two reports carry that would tie them to one person. A
     * sign-out starts a new one, so the next person's reports can't be linked to the last one's.
     */
    @Test
    fun resetStartsANewSessionSoReportsBeforeAndAfterCannotBeLinked() {
        start("ck_account_a")
        for (id in listOf("fb_1", "fb_2", "fb_3")) {
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"$id\"}"))
        }

        submit("the first user's report")
        submit("the first user's second report")
        CatchDev.reset()
        submit("the next user's report")

        val sessions = List(3) { sessionIdIn(server.takeRequest().body.readUtf8()) }
        assertEquals("one person's reports share a session", sessions[0], sessions[1])
        assertNotEquals("the next person's don't", sessions[1], sessions[2])
        assertTrue(sessions[2].matches(Regex("ses_[0-9a-f]{16}")))
    }

    /**
     * `start()` waits a day before it takes what a reporter left staged (another of the app's
     * processes may have it open). A sign-out doesn't wait: nothing of the last user's stays.
     */
    @Test
    fun resetDeletesTheFilesAReporterLeftStaged() {
        start("ck_account_a")
        val staged = AttachmentStaging.newFile(context, "reporter-killed-with-the-app").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        start("ck_account_a") // the next launch: too soon for start() to take it
        assertTrue(staged.exists())

        CatchDev.reset()

        assertFalse(staged.exists())
    }

    /**
     * An app that signs the last user out at launch calls `reset()` before it has called
     * `start()`. There is no context yet to find the queue with, so the next `start()` deletes
     * it — before its flush, not after — wherever an SDK version kept it.
     */
    @Test
    fun resetBeforeStartDeletesTheQueueWhenTheSdkStarts() {
        val sameAccount = Configuration("ck_account_a", endpoint()).destination
        assertTrue(outbox().enqueue(FeedbackReport("left by the last user"), emptyList(), sameAccount))
        val legacy = FeedbackOutbox(FeedbackOutbox.legacyDirectory(context))
        assertTrue(legacy.enqueue(FeedbackReport("left by the last user, by an older SDK"), emptyList(), sameAccount))

        CatchDev.reset()
        assertEquals("nothing could be deleted yet", 1, outbox().count())

        start("ck_account_a")

        assertEquals(0, outbox().count())
        assertFalse(FeedbackOutbox.legacyDirectory(context).exists())
        assertEquals("deleted before the flush, not sent by it", 0, server.requestCount)
        idle()
        assertTrue(heard.isEmpty())
    }

    // MARK: - The endpoint must be https

    @Test
    fun anEndpointThatIsNotHttpsStopsTheSdkAndSaysSo() {
        start("ck_account_a") // a working configuration first

        CatchDev.start(context, "ck_account_a", "http://feedback.example.com")
        CatchDev.awaitOutboxIdleForTesting()

        assertTrue(
            "the developer sees why, with debug logging off",
            ShadowLog.getLogsForTag("CatchDev").any { it.type == Log.ERROR && it.msg.contains("the endpoint must be an https:// URL") },
        )
        val outcome = submit("typed while the SDK is stopped") as OutboxDelivery.Outcome.Rejected
        assertEquals(CatchDevError.NotStarted, outcome.error)
        assertEquals("nothing was sent — not even to the endpoint that worked a moment ago", 0, server.requestCount)
        val (success, feedbackId, error) = heard.single()
        assertFalse(success)
        assertNull(feedbackId)
        assertEquals(CatchDevError.NotStarted, error)
    }

    /**
     * A blank endpoint is usually a config value that was never filled in. It means the default,
     * as on iOS (where a blank value parses to no URL), rather than leaving the SDK stopped or,
     * as before, running with "" while every report sat in the queue for good.
     */
    @Test
    fun aBlankEndpointMeansTheDefault() {
        CatchDev.start(context, "ck_account_a", "  ")
        CatchDev.awaitOutboxIdleForTesting()
        assertEquals(Configuration.DEFAULT_ENDPOINT, CatchDev.endpointForTesting)

        CatchDev.start(context, "ck_account_a", "")
        CatchDev.awaitOutboxIdleForTesting()
        assertEquals(Configuration.DEFAULT_ENDPOINT, CatchDev.endpointForTesting)
        assertTrue(ShadowLog.getLogsForTag("CatchDev").none { it.type == Log.ERROR })
    }

    /** Local development: plain http to this machine is accepted, stray whitespace and slash included. */
    @Test
    fun aLocalHttpEndpointIsAcceptedAndTidied() {
        CatchDev.start(context, "ck_account_a", "  ${endpoint()}/ ")
        CatchDev.awaitOutboxIdleForTesting()
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_local\"}"))

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_local"), submit("from a local build"))
        assertEquals("/api/v1/feedback/report", server.takeRequest().path)
    }

    // MARK: - Helpers

    private fun endpoint() = "http://127.0.0.1:${server.port}"

    /** Start, and wait for the flush that start() kicks off, so a test never races it. */
    private fun start(apiKey: String) {
        CatchDev.start(context, apiKey, endpoint())
        CatchDev.awaitOutboxIdleForTesting()
    }

    private fun outbox() = FeedbackOutbox(FeedbackOutbox.defaultDirectory(context))

    /** Submit like the reporter does, and wait for the delivery worker to finish with it. */
    private fun submit(message: String): OutboxDelivery.Outcome {
        val done = CountDownLatch(1)
        var outcome: OutboxDelivery.Outcome? = null
        CatchDev.submit(message = message) {
            outcome = it
            done.countDown()
        }
        assertTrue("submit did not complete", done.await(10, TimeUnit.SECONDS))
        idle()
        return outcome!!
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The session id a report's `meta` field carries. */
    private fun sessionIdIn(body: String): String =
        Regex("\"catchdev\\.sessionId\":\"(ses_[0-9a-f]+)\"").find(body)?.groupValues?.get(1)
            ?: throw AssertionError("no session id in the report")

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
