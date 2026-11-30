package dev.catchdev

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Wait, never spin, and never retry sooner than `retry-after`" (the SDK wire contract). The
 * backend answers too many reports, or too many upload-URL requests, with a 429 and
 * `retry-after: 60`. From then on nothing goes to that backend under that key until the time has
 * passed: not a flush (launch, reconnect, foreground), not a new Send, not the rest of the
 * delivery that was told. The time is kept on disk, so a relaunch waits too. It is capped at an
 * hour, and a header that says nothing usable is ignored.
 *
 * The clock is the test's own, so a minute later takes no time. Robolectric (for `org.json` and
 * a real `noBackupFilesDir`) with a loopback `MockWebServer`, as in `FeedbackOutboxTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RetryAfterTest {
    private lateinit var server: MockWebServer
    private lateinit var root: File

    /** The test's clock, epoch millis. Starts at the real time: reports carry the real time. */
    private var now = 0L

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        root = FeedbackOutbox.defaultDirectory(ApplicationProvider.getApplicationContext<Context>())
        root.deleteRecursively()
        now = System.currentTimeMillis()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        root.deleteRecursively()
    }

    // MARK: - Inside the window, nothing; after it, the report

    @Test
    fun aFlushInsideTheWaitSendsNothingAndOneAfterItSends() {
        val outbox = FeedbackOutbox(root)
        queue(outbox, "Checkout is broken")
        server.enqueue(rateLimited("60"))
        assertEquals("a 429 keeps the report", listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        assertEquals(1, recorded().size)

        now += 30_000
        assertTrue("30 s in: nothing", flush(outbox).isEmpty())
        now += 29_000
        assertTrue("59 s in: still nothing", flush(outbox).isEmpty())
        assertEquals("the backend heard nothing inside the window", 0, recorded().size)

        now += 2_000
        server.enqueue(ok("fb_1"))
        assertEquals("61 s in: delivered", listOf(OutboxDelivery.Outcome.Delivered("fb_1")), flush(outbox))
        assertEquals(0, outbox.count())
    }

    /** A new Send is a delivery to the same backend: it is saved, and sent once the wait is over. */
    @Test
    fun aSendInsideTheWaitIsSavedWithoutContactingTheBackend() {
        val outbox = FeedbackOutbox(root)
        queue(outbox, "first")
        server.enqueue(rateLimited("60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        recorded()

        now += 10_000
        val second = queue(outbox, "second")
        assertEquals(OutboxDelivery.Outcome.Queued, deliverAsASendWould(outbox, second.reportId))
        assertEquals("the Send asked nothing of the backend", 0, recorded().size)
        assertEquals(2, outbox.count())
    }

    /** The report POST is not the only request that is told to wait. */
    @Test
    fun theUploadUrlRequestIsHeldToTheSameRule() {
        var mints = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
                when (request.path) {
                    "/api/v1/feedback/upload-url" ->
                        if (++mints == 1) {
                            rateLimited("60")
                        } else {
                            MockResponse().setBody("{\"uploadUrl\":\"http://127.0.0.1:${server.port}/put/$mints\",\"key\":\"feedback/uploads/$mints.jpg\"}")
                        }
                    "/api/v1/feedback/report" -> ok("fb_1", stored = 2)
                    else -> MockResponse() // the R2 PUTs
                }
            }
        }
        val outbox = FeedbackOutbox(root)
        queue(outbox, "Two screenshots", listOf(screenshot(), screenshot()))

        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        assertEquals(
            "told to wait, the delivery stopped: no second upload URL, and no report",
            listOf("/api/v1/feedback/upload-url"),
            recorded().map { it.path },
        )
        assertEquals("nothing was counted against the report", 0, outbox.incompleteAttempts(outbox.pending().single().reportId))

        now += 30_000
        assertTrue(flush(outbox).isEmpty())
        assertEquals(0, recorded().size)

        now += 31_000
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_1")), flush(outbox))
        assertEquals(
            listOf("/api/v1/feedback/upload-url", "/put/2", "/api/v1/feedback/upload-url", "/put/3", "/api/v1/feedback/report"),
            recorded().map { it.path },
        )
    }

    // MARK: - Kept on disk

    @Test
    fun theWaitOutlivesTheOutboxThatWasTold() {
        queue(FeedbackOutbox(root), "Sent just before the app was closed")
        server.enqueue(rateLimited("60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(FeedbackOutbox(root)))
        recorded()
        assertTrue("written down beside the queue", File(root, FeedbackOutbox.RETRY_AFTER).isFile)

        now += 30_000
        assertTrue("a relaunch reads the same wait", flush(FeedbackOutbox(root)).isEmpty())
        assertEquals(0, recorded().size)

        now += 31_000
        server.enqueue(ok("fb_after_relaunch"))
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_after_relaunch")), flush(FeedbackOutbox(root)))
    }

    /** The wait belongs to the key and endpoint that were told; another account's reports still go. */
    @Test
    fun theWaitIsKeptForTheDestinationThatWasTold() {
        val outbox = FeedbackOutbox(root)
        val limited = config("ck_busy_key")
        val other = config("ck_other_key")
        queue(outbox, "for the busy key", config = limited)
        queue(outbox, "for the other key", config = other)

        server.enqueue(rateLimited("60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox, limited))
        server.enqueue(ok("fb_other"))
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_other")), flush(outbox, other))
        assertEquals(listOf("ck_busy_key", "ck_other_key"), recorded().map { it.getHeader("x-access-token") })

        now += 10_000
        assertTrue("the busy key still waits", flush(outbox, limited).isEmpty())
        assertEquals(0, recorded().size)
    }

    // MARK: - What a header can ask for

    /** A broken server must not freeze the queue for days: an hour at most. */
    @Test
    fun anAbsurdRetryAfterIsCappedAtAnHour() {
        for (header in listOf("86400", "99999999999999999999999")) {
            root.deleteRecursively()
            val outbox = FeedbackOutbox(root)
            queue(outbox, "asked to wait $header s")
            val asked = now
            server.enqueue(rateLimited(header))
            assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
            recorded()

            now = asked + 59 * 60_000
            assertTrue("$header: 59 min in, still waiting", flush(outbox).isEmpty())
            assertEquals(0, recorded().size)

            now = asked + 61 * 60_000
            server.enqueue(ok("fb_$header"))
            assertEquals("$header: an hour is the most", listOf(OutboxDelivery.Outcome.Delivered("fb_$header")), flush(outbox))
            recorded()
        }
    }

    /**
     * No header, or one that isn't a whole number of seconds, asks for nothing: the report is
     * retried as any 429 was before, on the next launch, reconnect or foreground.
     */
    @Test
    fun aMissingOrUnusableRetryAfterIsIgnored() {
        val outbox = FeedbackOutbox(root)
        for (header in listOf(null, "", "soon", "-5", "1.5", "Wed, 21 Oct 2026 07:28:00 GMT", "0")) {
            queue(outbox, "with retry-after ${header ?: "missing"}")
            server.enqueue(rateLimited(header))
            assertEquals("$header", listOf(OutboxDelivery.Outcome.Queued), flush(outbox))

            now += 1_000
            server.enqueue(ok("fb_ok"))
            assertEquals("$header: a second later it goes", listOf(OutboxDelivery.Outcome.Delivered("fb_ok")), flush(outbox))
            assertEquals(2, recorded().size)
        }
        assertTrue("nothing was recorded", !File(root, FeedbackOutbox.RETRY_AFTER).exists())
    }

    @Test
    fun retryAfterIsReadAsWholeSecondsUpToAnHour() {
        assertEquals(60_000L, OutboxDelivery.retryAfterMs("60"))
        assertEquals(60_000L, OutboxDelivery.retryAfterMs(" 60 "))
        assertEquals(1_000L, OutboxDelivery.retryAfterMs("1"))
        assertEquals(3_600_000L, OutboxDelivery.MAX_RETRY_AFTER_MS)
        assertEquals(3_600_000L, OutboxDelivery.retryAfterMs("3600"))
        assertEquals(3_600_000L, OutboxDelivery.retryAfterMs("3601"))
        assertEquals("more digits than a Long", 3_600_000L, OutboxDelivery.retryAfterMs("99999999999999999999999"))
        for (nothing in listOf(null, "", "   ", "0", "-1", "+60", "1.5", "60s", "soon", "Wed, 21 Oct 2026 07:28:00 GMT", "٦٠")) {
            assertNull("\"$nothing\" asks for no wait", OutboxDelivery.retryAfterMs(nothing))
        }
    }

    /**
     * A wait is recorded against the device clock. Set back, the clock would make a minute last
     * for however far it went back; a recorded time further ahead than the cap isn't obeyed.
     */
    @Test
    fun aClockSetBackDoesNotStretchTheWait() {
        val outbox = FeedbackOutbox(root)
        queue(outbox, "before the clock moved")
        server.enqueue(rateLimited("60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        recorded()

        now -= 2 * 60 * 60_000 // two hours back: the minute's end is now over two hours away
        server.enqueue(ok("fb_after_clock_change"))
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_after_clock_change")), flush(outbox))
    }

    /**
     * The same rule in the SDK as an app uses it: a Send answered 429, then a second Send right
     * after. The second is saved, and the backend hears nothing of it.
     */
    @Test
    fun aSecondSendRightAfterA429IsSavedAndNotSent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        CatchDev.stopForTesting()
        CatchDev.start(context, "ck_test_key", "http://127.0.0.1:${server.port}")
        CatchDev.awaitOutboxIdleForTesting()
        try {
            server.enqueue(rateLimited("60"))
            assertEquals(OutboxDelivery.Outcome.Queued, submit("the first, answered 429"))
            assertEquals(OutboxDelivery.Outcome.Queued, submit("the second, a moment later"))
            CatchDev.flushOutbox() // as a reconnect or a return to the foreground would
            CatchDev.awaitOutboxIdleForTesting()
            assertEquals("only the first reached the backend", 1, server.requestCount)
        } finally {
            CatchDev.reset()
            CatchDev.stopForTesting()
        }
    }

    // MARK: - Helpers

    private fun config(key: String = "k") = Configuration(key, "http://127.0.0.1:${server.port}")

    private fun queue(
        outbox: FeedbackOutbox,
        message: String,
        blobs: List<PendingBlob> = emptyList(),
        config: Configuration = config(),
    ): FeedbackReport {
        val report = FeedbackReport(message).apply { platform = "android" }
        assertTrue("queued", outbox.enqueue(report, blobs, config.destination))
        return report
    }

    private fun screenshot() =
        PendingBlob(AttachmentKind.SCREENSHOT, "image/jpeg", "screenshot.jpg", annotated = false, data = byteArrayOf(1, 2, 3))

    private fun delivery(outbox: FeedbackOutbox) =
        OutboxDelivery(outbox, FeedbackClient(boundaryProvider = { "B" }), AttachmentUploader(), clock = { now })

    /** One flush, as a launch, a reconnect or a return to the foreground runs it. */
    private fun flush(outbox: FeedbackOutbox, config: Configuration = config()): List<OutboxDelivery.Outcome> {
        val outcomes = mutableListOf<OutboxDelivery.Outcome>()
        delivery(outbox).flush(config) { outcomes += it }
        return outcomes
    }

    /** Deliver one entry the way `CatchDev.submit` does: own it, deliver it by id, let it go. */
    private fun deliverAsASendWould(outbox: FeedbackOutbox, reportId: String): OutboxDelivery.Outcome {
        outbox.hold(reportId)
        return try {
            delivery(outbox).deliverHeld(reportId, config())
        } finally {
            outbox.release(reportId)
        }
    }

    private fun submit(message: String): OutboxDelivery.Outcome {
        val done = CountDownLatch(1)
        var outcome: OutboxDelivery.Outcome? = null
        CatchDev.submit(message = message) {
            outcome = it
            done.countDown()
        }
        assertTrue("submit did not complete", done.await(10, TimeUnit.SECONDS))
        return outcome!!
    }

    private fun rateLimited(retryAfter: String?) =
        MockResponse().setResponseCode(429)
            .setBody("{\"statusCode\":429,\"message\":\"Too many reports for this key. Try again in a minute.\"}")
            .apply { if (retryAfter != null) setHeader("retry-after", retryAfter) }

    private fun ok(id: String, stored: Int? = null) =
        MockResponse().setBody(if (stored == null) "{\"id\":\"$id\"}" else "{\"id\":\"$id\",\"attachments\":$stored}")

    /** Every request the server has received and nobody has taken yet, in order. */
    private fun recorded(): List<RecordedRequest> =
        generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.toList()
}
