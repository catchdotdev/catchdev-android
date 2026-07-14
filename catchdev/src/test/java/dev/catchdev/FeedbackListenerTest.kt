package dev.catchdev

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [CatchDev.OnFeedbackSentListener] — the host's only signal that a report reached the backend.
 *
 * The rule it must obey: **it fires on REAL DELIVERY, never on a queue.** A report the SDK
 * durably persisted but hasn't delivered yet (offline, 5xx, rate-limited) is a *success* for the
 * user — the reporter shows "Saved", not an error — but it is emphatically NOT a delivery, and a
 * host that logs/analytics-tracks "feedback sent" off this callback must not be told otherwise.
 * It fires later, when the flush actually lands the report.
 *
 * Robolectric (real `filesDir`, real `org.json`) with a loopback `MockWebServer`. The listener is
 * dispatched on the main thread, so each assertion idles the (paused) main looper first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedbackListenerTest {
    /** (success, feedbackId, error) as handed to the host, in order. */
    private val delivered = CopyOnWriteArrayList<Triple<Boolean, String?, Throwable?>>()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        CatchDev.start(context, "k", server.url("/").toString().trimEnd('/'))
        CatchDev.clearOutboxForTesting() // hermetic: no queue inherited from an earlier test
        delivered.clear()
        CatchDev.setOnFeedbackSentListener { success, feedbackId, error ->
            delivered += Triple(success, feedbackId, error)
        }
    }

    @After
    fun tearDown() {
        CatchDev.setOnFeedbackSentListener(null)
        CatchDev.clearOutboxForTesting()
        runCatching { server.shutdown() }
    }

    // MARK: - Real delivery

    @Test
    fun listenerFiresOnRealDelivery() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}"))

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), submit("Login is broken"))

        assertEquals(1, delivered.size)
        val (success, feedbackId, error) = delivered.single()
        assertTrue(success)
        assertEquals("fb_1", feedbackId)
        assertNull(error)
    }

    /**
     * A 2xx with no `id` in the body is still a delivery. Handing the host an empty string is a
     * trap — it looks like a value and is useless as one — so it is normalized to the report's
     * own stable id, which is what the backend deduped on anyway (the Apple SDK does the same).
     */
    @Test
    fun anEmptyServerIdIsNormalizedToTheReportId() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val outcome = submit("No id in the ack")

        val id = (outcome as OutboxDelivery.Outcome.Delivered).feedbackId
        assertTrue("never an empty id", id.isNotEmpty())
        assertEquals(listOf(Triple(true, id, null)), delivered.toList())
    }

    // MARK: - Queued is NOT a delivery

    @Test
    fun listenerDoesNotFireWhenTheReportIsMerelyQueuedOffline() {
        server.shutdown() // offline: every connection is refused

        assertEquals("offline is a queue, not an error", OutboxDelivery.Outcome.Queued, submit("Offline note"))

        idle()
        assertEquals("a queued report has NOT been sent — the host must not be told it was", 0, delivered.size)
        assertEquals("...and it is still on disk, waiting", 1, outbox().count())
    }

    @Test
    fun listenerDoesNotFireWhenTheServerIsUnavailable() {
        server.enqueue(MockResponse().setResponseCode(503))

        assertEquals(OutboxDelivery.Outcome.Queued, submit("Server is down"))

        idle()
        assertEquals(0, delivered.size)
        assertEquals(1, outbox().count())
    }

    @Test
    fun listenerDoesNotFireWhenTheReportIsRateLimited() {
        server.enqueue(MockResponse().setResponseCode(429)) // retryable 4xx — "not now", not "no"

        assertEquals(OutboxDelivery.Outcome.Queued, submit("Rate limited"))

        idle()
        assertEquals(0, delivered.size)
        assertEquals(1, outbox().count())
    }

    /** ...and then it fires — exactly once — when the queued report actually lands. */
    @Test
    fun listenerFiresOnceTheQueuedReportIsFinallyDelivered() {
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(OutboxDelivery.Outcome.Queued, submit("Send me later"))
        idle()
        assertEquals("still nothing — it is only queued", 0, delivered.size)

        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_late\"}"))
        CatchDev.flushOutbox()

        awaitListener(1)
        assertEquals("delivered exactly once, on the flush that landed it", 1, delivered.size)
        assertEquals(Triple(true, "fb_late", null), delivered.single())
        assertEquals(0, outbox().count())
    }

    // MARK: - Permanent rejection

    @Test
    fun listenerFiresWithTheErrorWhenTheReportIsPermanentlyRejected() {
        server.enqueue(MockResponse().setResponseCode(401))

        assertTrue(submit("Bad key") is OutboxDelivery.Outcome.Rejected)

        assertEquals(1, delivered.size)
        val (success, feedbackId, error) = delivered.single()
        assertTrue("a permanent rejection is a failure, not a delivery", !success)
        assertNull(feedbackId)
        assertEquals(401, (error as CatchDevError.Server).status)
    }

    // MARK: - Helpers

    /** Submit like the reporter does, and wait for the delivery worker to finish with it. */
    private fun submit(message: String): OutboxDelivery.Outcome {
        val done = CountDownLatch(1)
        var outcome: OutboxDelivery.Outcome? = null
        CatchDev.submit(message = message) {
            outcome = it
            done.countDown()
        }
        assertTrue("submit did not complete", done.await(10, TimeUnit.SECONDS))
        idle() // the listener is posted to the main thread
        return outcome!!
    }

    /** Run whatever the delivery worker posted to the (paused) main looper. */
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The listener fires from a background flush — poll the main looper until it lands. */
    private fun awaitListener(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (delivered.size >= count) return
            Thread.sleep(25)
        }
        idle()
        assertEquals("the listener never fired", count, delivered.size)
    }

    private fun outbox() =
        FeedbackOutbox(FeedbackOutbox.defaultDirectory(ApplicationProvider.getApplicationContext()))
}
