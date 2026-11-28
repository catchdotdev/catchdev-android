package dev.catchdev

import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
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

    // MARK: - Attachments: final outcomes only

    /** The report landed but its screenshot didn't: that's not final, so the host hears nothing yet. */
    @Test
    fun listenerStaysSilentWhileAttachmentsArePending() {
        route(putStatus = { 403 })

        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), submit("With a screenshot", listOf(screenshot())))

        idle()
        assertEquals("pending is not a final outcome", 0, delivered.size)
        assertEquals("...and the entry waits for the retry", 1, outbox().count())
    }

    /** ...and once a retry lands the attachment, it fires — exactly once — as a success. */
    @Test
    fun listenerFiresOnceThePendingAttachmentFinallyLands() {
        route(putStatus = { n -> if (n == 1) 403 else 200 }, stored = { n -> n - 1 })
        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), submit("With a screenshot", listOf(screenshot())))
        idle()
        assertEquals(0, delivered.size)

        // The failed attempt was two minutes ago, so the first backoff step (60 s) has passed.
        val reportId = outbox().pending().single().reportId
        File(FeedbackOutbox.defaultDirectory(ApplicationProvider.getApplicationContext()), "$reportId/attempts")
            .setLastModified(System.currentTimeMillis() - 2 * 60_000)
        CatchDev.flushOutbox()

        awaitListener(1)
        assertEquals(Triple(true, "fb_1", null), delivered.single())
        assertEquals(0, outbox().count())
    }

    /**
     * Giving up is a FAILURE that still names the report: `onResult(false, feedbackId, error)`,
     * with an additive error type carrying the reportId, how many attachments are missing, and
     * the underlying error. The warning is logged even with debug logging off.
     */
    @Test
    fun listenerHearsAGiveUpAsAFailureCarryingTheReportsId() {
        CatchDev.isDebugLoggingEnabled = false
        route(putStatus = { 403 }, stored = { 0 })
        // A week-old report that has already failed four attempts that reached the backend.
        val old = FeedbackReport("Old report").apply { time = Timestamps.format(System.currentTimeMillis() - 8 * DAY_MS) }
        val box = outbox()
        assertTrue(box.enqueue(old, listOf(screenshot()), configuration().destination))
        repeat(4) { box.recordIncompleteAttempt(old.reportId, "fb_1", at = System.currentTimeMillis() - DAY_MS) }

        CatchDev.flushOutbox()

        awaitListener(1)
        val (success, feedbackId, error) = delivered.single()
        assertTrue("giving up is a failure", !success)
        assertEquals("but the report itself is on the backend", "fb_1", feedbackId)
        error as CatchDevAttachmentsNotDelivered
        assertEquals(old.reportId, error.reportId)
        assertEquals(1, error.missingCount)
        assertEquals(403, (error.underlyingError as CatchDevError.Server).status)
        assertEquals(0, outbox().count())
        assertTrue(
            "never silent",
            ShadowLog.getLogsForTag("CatchDev").any { it.type == Log.WARN && it.msg.contains("gave up on screenshot attachment 0 of report ${old.reportId}") },
        )
    }

    /**
     * With no durable outbox (the disk refuses the entry) there is nothing to retry from, so an
     * incomplete attempt is final at once: the same failure, and the reporter's Send button
     * re-sends under the same report id.
     */
    @Test
    fun withoutADurableOutboxAnIncompleteSendFailsAtOnce() {
        val root = FeedbackOutbox.defaultDirectory(ApplicationProvider.getApplicationContext())
        root.deleteRecursively()
        root.parentFile!!.mkdirs()
        root.writeText("a file where the outbox directory should be") // every enqueue now fails
        route(putStatus = { 403 }, stored = { 0 })

        val outcome = submit("No disk", listOf(screenshot())) as OutboxDelivery.Outcome.Rejected

        assertEquals("fb_1", outcome.feedbackId)
        assertEquals(1, (outcome.error as CatchDevAttachmentsNotDelivered).missingCount)
        val (success, feedbackId, error) = delivered.single()
        assertTrue(!success)
        assertEquals("fb_1", feedbackId)
        assertTrue(error is CatchDevAttachmentsNotDelivered)
        assertTrue("the report itself was still POSTed", server.requestCount >= 3)
    }

    /**
     * Without a durable outbox the attachments upload from where they are. A staged file that is
     * gone (see AttachmentStaging.reap) is left out there too, with a warning: no upload URL is
     * asked for it, and the report and its other attachments are delivered.
     */
    @Test
    fun withoutADurableOutboxAFileThatIsGoneIsLeftOutNotUploaded() {
        val root = FeedbackOutbox.defaultDirectory(ApplicationProvider.getApplicationContext())
        root.deleteRecursively()
        root.parentFile!!.mkdirs()
        root.writeText("a file where the outbox directory should be") // every enqueue now fails
        route()
        val gone = PendingBlob(AttachmentKind.FILE, "text/plain", "gone.txt", annotated = false, file = File(root.parentFile, "reaped.txt"))

        val outcome = submit("No disk, and a file that is gone", listOf(screenshot(), gone))

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), outcome)
        val paths = generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.map { it.path }.toList()
        assertEquals("the screenshot's upload, its PUT, the report", 3, paths.size)
        assertEquals(1, paths.count { it == "/api/v1/feedback/upload-url" })
        assertTrue(
            ShadowLog.getLogsForTag("CatchDev").any { it.type == Log.WARN && it.msg.contains("a file attachment could not be read") },
        )
    }

    // MARK: - Evicted by the outbox caps

    @Test
    fun anEvictedReportsOutcomeSaysWhatWasLost() {
        val never = CatchDev.outcomeForEviction(FeedbackOutbox.EvictedReport("r1", feedbackId = null, attempts = 0, missingAttachments = 2))
        assertNull("never delivered: there is no backend id", never.feedbackId)
        assertEquals("r1", (never.error as CatchDevOutboxFull).reportId)

        val acked = CatchDev.outcomeForEviction(FeedbackOutbox.EvictedReport("r2", "fb_2", attempts = 3, missingAttachments = 2))
        assertEquals("fb_2", acked.feedbackId)
        val lost = acked.error as CatchDevAttachmentsNotDelivered
        assertEquals("r2", lost.reportId)
        assertEquals(2, lost.missingCount)
        assertEquals("r2", (lost.underlyingError as CatchDevOutboxFull).reportId)

        // Acked with every byte uploaded is only still queued because the backend didn't store a
        // reference — that's at least one missing. No stored backend id falls back to the reportId.
        val shortfall = CatchDev.outcomeForEviction(FeedbackOutbox.EvictedReport("r3", null, attempts = 1, missingAttachments = 0))
        assertEquals("r3", shortfall.feedbackId)
        assertEquals(1, (shortfall.error as CatchDevAttachmentsNotDelivered).missingCount)
    }

    /** An offline user files report after report; once the outbox is full, the oldest is lost — and the host hears so. */
    @Test
    fun fillingTheOutboxOfflineTellsTheHostTheOldestReportWasLost() {
        server.shutdown() // offline: everything queues
        submit("report 0")
        val oldest = outbox().pending().single().reportId
        Thread.sleep(5) // keep its timestamp strictly the oldest

        repeat(FeedbackOutbox.MAX_ENTRIES) { submit("report ${it + 1}") } // one more than fits

        awaitListener(1)
        val (success, feedbackId, error) = delivered.single()
        assertFalse(success)
        assertNull(feedbackId)
        assertEquals(oldest, (error as CatchDevOutboxFull).reportId)
        assertEquals(FeedbackOutbox.MAX_ENTRIES, outbox().count())
    }

    /** A report whose text landed but whose screenshot is still pending: evicting it loses the screenshot. */
    @Test
    fun evictingAReportWhoseTextLandedTellsTheHostItsAttachmentsWereLost() {
        route(putStatus = { 403 }, stored = { 0 })
        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), submit("With a screenshot", listOf(screenshot())))
        val oldest = outbox().pending().single().reportId
        Thread.sleep(5)
        server.shutdown()

        repeat(FeedbackOutbox.MAX_ENTRIES) { submit("offline ${it + 1}") }

        awaitListener(1)
        val (success, feedbackId, error) = delivered.single()
        assertFalse(success)
        assertEquals("the report itself is on the backend", "fb_1", feedbackId)
        error as CatchDevAttachmentsNotDelivered
        assertEquals(oldest, error.reportId)
        assertEquals(1, error.missingCount)
        assertEquals(oldest, (error.underlyingError as CatchDevOutboxFull).reportId)
    }

    // MARK: - Helpers

    /** Submit like the reporter does, and wait for the delivery worker to finish with it. */
    private fun submit(message: String, attachments: List<PendingBlob> = emptyList()): OutboxDelivery.Outcome {
        val done = CountDownLatch(1)
        var outcome: OutboxDelivery.Outcome? = null
        CatchDev.submit(message = message, attachments = attachments) {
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

    /** The key and endpoint [setUp] started the SDK with. */
    private fun configuration() = Configuration("k", server.url("/").toString().trimEnd('/'))

    private fun screenshot() =
        PendingBlob(AttachmentKind.SCREENSHOT, "image/jpeg", "screenshot.jpg", annotated = false, data = byteArrayOf(1, 2, 3))

    /**
     * Route by path: every mint hands out a fresh key, [putStatus] answers the n-th R2 PUT, and
     * the n-th report POST acks `fb_1` with [stored] attachments stored (omitted when null).
     */
    private fun route(putStatus: (Int) -> Int = { 200 }, stored: (Int) -> Int? = { null }) {
        server.dispatcher = object : Dispatcher() {
            private var mints = 0
            private var puts = 0
            private var posts = 0

            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
                val path = request.path.orEmpty()
                when {
                    path == "/api/v1/feedback/upload-url" -> {
                        val key = "k${++mints}"
                        MockResponse().setResponseCode(200)
                            .setBody("{\"uploadUrl\":\"${server.url("/put/$key")}\",\"key\":\"feedback/uploads/$key\"}")
                    }
                    path.startsWith("/put/") -> MockResponse().setResponseCode(putStatus(++puts))
                    path == "/api/v1/feedback/report" -> {
                        val count = stored(++posts)
                        MockResponse().setResponseCode(200)
                            .setBody(if (count == null) "{\"id\":\"fb_1\"}" else "{\"id\":\"fb_1\",\"attachments\":$count}")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
