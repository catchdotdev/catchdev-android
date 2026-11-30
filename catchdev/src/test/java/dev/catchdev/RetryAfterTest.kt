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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * "Wait, never spin, and never retry sooner than `retry-after`" (the SDK wire contract). The
 * backend answers too many reports, or too many upload-URL requests, with a 429 and
 * `retry-after: 60`. From then on nothing goes to that backend under that key until the time has
 * passed: not a flush (launch, reconnect, foreground), not a new Send, not the next request of a
 * delivery already under way, not the send that runs when nothing can be saved. The time is kept
 * on disk, so a relaunch waits too, and `reset()` leaves it. It is capped at an hour, a header that
 * says nothing usable is ignored, and so is one on any status but 429.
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
    fun aSecondSendRightAfterA429IsSavedAndNotSent() = withTheSdkStarted {
        server.enqueue(rateLimited("60"))
        assertEquals(OutboxDelivery.Outcome.Queued, submit("the first, answered 429"))
        assertEquals(OutboxDelivery.Outcome.Queued, submit("the second, a moment later"))
        CatchDev.flushOutbox() // as a reconnect or a return to the foreground would
        CatchDev.awaitOutboxIdleForTesting()
        assertEquals("only the first reached the backend", 1, server.requestCount)
    }

    // MARK: - Every delivery, every request

    /**
     * Two deliveries at once: the user's Send is uploading its first screenshot when a flush of
     * another report is answered 429. The Send asks the API for nothing more: its next upload URL
     * and its report wait with the rest. Its upload already under way goes to storage, not to
     * the API, and finishes, and its receipt is kept.
     */
    @Test
    fun aDeliveryUnderWayStopsBeforeItsNextRequestWhenAnotherIsTold429() {
        val outbox = FeedbackOutbox(root)
        val older = FeedbackReport("older, no attachments").apply {
            platform = "android"
            time = Timestamps.format(now - 60_000)
        }
        assertTrue(outbox.enqueue(older, emptyList(), config().destination))

        val uploading = CountDownLatch(1)
        val finishUpload = CountDownLatch(1)
        val arrivals = Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : Dispatcher() {
            private var mints = 0

            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val label = when {
                    path != "/api/v1/feedback/report" -> path
                    request.body.readUtf8().contains("older, no attachments") -> "report(older)"
                    else -> "report(send)"
                }
                arrivals += label
                return when {
                    path == "/api/v1/feedback/upload-url" -> synchronized(this) {
                        mints += 1
                        MockResponse().setBody("{\"uploadUrl\":\"http://127.0.0.1:${server.port}/put/$mints\",\"key\":\"feedback/uploads/$mints.jpg\"}")
                    }
                    path == "/put/1" -> {
                        uploading.countDown()
                        finishUpload.await(10, TimeUnit.SECONDS)
                        MockResponse()
                    }
                    path.startsWith("/put/") -> MockResponse()
                    label == "report(older)" -> rateLimited("60")
                    else -> ok("fb_send", stored = 2)
                }
            }
        }

        // The user's Send, owned and delivered on a thread of its own, as CatchDev.submit does.
        val send = FeedbackReport("the Send, two screenshots").apply { platform = "android" }
        outbox.hold(send.reportId)
        assertTrue(outbox.enqueue(send, listOf(screenshot(), screenshot()), config().destination))
        val sendOutcome = AtomicReference<OutboxDelivery.Outcome>()
        val sender = Thread {
            try {
                sendOutcome.set(delivery(outbox).deliverHeld(send.reportId, config()))
            } finally {
                outbox.release(send.reportId)
            }
        }
        sender.start()
        assertTrue("the Send's first upload is under way", uploading.await(10, TimeUnit.SECONDS))

        assertEquals("a reconnect's flush of the older report is told to wait", listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        val toldAt = arrivals.size

        finishUpload.countDown()
        sender.join(15_000)
        assertEquals("the Send asked the API for nothing more", emptyList<String>(), arrivals.drop(toldAt).filterNot { it.startsWith("/put/") })
        assertEquals(OutboxDelivery.Outcome.Queued, sendOutcome.get())
        assertEquals("the screenshot that went up is kept for later", 1, outbox.entry(send.reportId)!!.report.attachments.size)
    }

    /**
     * A report that can't be saved (no room on disk) is sent straight from memory. Inside the wait
     * it isn't sent at all: with nothing saved to send later it ends refused, as the 429 it would
     * have met, and the reporter offers Send again.
     */
    @Test
    fun aSendThatCannotBeSavedIsNotSentInsideTheWait() = withTheSdkStarted {
        server.enqueue(rateLimited("60"))
        assertEquals(OutboxDelivery.Outcome.Queued, submit("the first, answered 429"))

        assertTrue(root.setWritable(false)) // a full disk: what is there reads, nothing new is written
        val second = try {
            submit("the second, which can't be saved")
        } finally {
            root.setWritable(true)
        }
        assertEquals(429, ((second as OutboxDelivery.Outcome.Rejected).error as CatchDevError.Server).status)
        assertEquals("inside the wait only the first reached the backend", 1, server.requestCount)
    }

    /**
     * The send that runs when a report can't be saved keeps the rule by itself. Its upload-URL
     * request is told 429: it records the wait, and the next such send checks the wait before its
     * own upload and asks for nothing. Here the outbox can't hold these two reports (a file sits
     * where each one's folder would go) but can still hold the wait. On a disk with no room at all
     * the wait couldn't be kept either, as on iOS: the next send would then ask, and be told again.
     */
    @Test
    fun aSendThatCannotBeSavedRecordsTheWaitItsUploadIsToldAndTheNextOneKeepsIt() = withTheSdkStarted {
        firstRequestIsTold429()
        val told = submit("the first, with a screenshot", listOf(screenshot()), reportId = cannotBeSaved("unsaved-first"))
        assertEquals(429, ((told as OutboxDelivery.Outcome.Rejected).error as CatchDevError.Server).status)
        assertEquals(listOf("/api/v1/feedback/upload-url"), recorded().map { it.path })

        val waited = submit("the second, with a screenshot, a moment later", listOf(screenshot()), reportId = cannotBeSaved("unsaved-second"))
        assertEquals(429, ((waited as OutboxDelivery.Outcome.Rejected).error as CatchDevError.Server).status)
        assertEquals("the second Send asked for nothing", emptyList<String?>(), recorded().map { it.path })
    }

    /** The same when the report itself is told 429. */
    @Test
    fun aSendThatCannotBeSavedRecordsTheWaitItsReportIsToldAndTheNextOneKeepsIt() = withTheSdkStarted {
        firstRequestIsTold429()
        val told = submit("the first, without attachments", reportId = cannotBeSaved("unsaved-first"))
        assertEquals(429, ((told as OutboxDelivery.Outcome.Rejected).error as CatchDevError.Server).status)
        assertEquals(listOf("/api/v1/feedback/report"), recorded().map { it.path })

        val waited = submit("the second, a moment later", reportId = cannotBeSaved("unsaved-second"))
        assertEquals(429, ((waited as OutboxDelivery.Outcome.Rejected).error as CatchDevError.Server).status)
        assertEquals("the second Send asked for nothing", emptyList<String?>(), recorded().map { it.path })
    }

    /** A sign-out deletes the user's reports, not the key's wait, as on iOS: the wait answers the app's key. */
    @Test
    fun resetKeepsTheWait() = withTheSdkStarted {
        server.enqueue(rateLimited("60"))
        assertEquals(OutboxDelivery.Outcome.Queued, submit("before sign-out, answered 429"))

        CatchDev.reset()
        assertEquals("the user's report is gone", 0, FeedbackOutbox(root).count())

        assertEquals(OutboxDelivery.Outcome.Queued, submit("after sign-out, a moment later"))
        assertEquals("and the wait still holds", 1, server.requestCount)
    }

    // MARK: - Which waits hold

    /**
     * A wait recorded while the device clock was far ahead ends far in the future. Once the clock
     * is put right it isn't obeyed, and it must not outrank the next 429's wait either: that one
     * is kept, and obeyed.
     */
    @Test
    fun aWaitRecordedWhileTheClockWasAheadDoesNotOutrankTheNextOne() {
        val outbox = FeedbackOutbox(root)
        val real = now
        now = real + 10L * 24 * 60 * 60 * 1000 // the device clock is ten days ahead
        queue(outbox, "sent while the clock was ahead")
        server.enqueue(rateLimited("60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        recorded()

        now = real // network time puts the clock right
        server.enqueue(rateLimited("60"))
        assertEquals("the stale wait isn't obeyed", listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        assertEquals(1, recorded().size)

        now += 1_000
        assertTrue("a second into the new minute: nothing", flush(outbox).isEmpty())
        assertEquals(0, recorded().size)
        now += 60_000
        server.enqueue(ok("fb_after_the_minute"))
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_after_the_minute")), flush(outbox))
    }

    /** A capped wait ends an hour ahead. A clock that steps back a little (NTP) must not void it. */
    @Test
    fun aCappedWaitSurvivesASmallClockStepBack() {
        val outbox = FeedbackOutbox(root)
        queue(outbox, "asked to wait an hour")
        server.enqueue(rateLimited("3600"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        recorded()

        now -= 1
        assertTrue("1 ms back: the hour still holds", flush(outbox).isEmpty())
        now -= 30_000
        assertTrue("30 s back: still", flush(outbox).isEmpty())
        assertEquals(0, recorded().size)
    }

    /** Only a 429's retry-after is obeyed, as on iOS: one on a 503 would be a proxy's. */
    @Test
    fun aRetryAfterOnAnyStatusButA429IsNotObeyed() {
        val outbox = FeedbackOutbox(root)
        queue(outbox, "answered 503 with a retry-after")
        server.enqueue(MockResponse().setResponseCode(503).setHeader("retry-after", "60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))

        now += 1_000
        server.enqueue(ok("fb_after_503"))
        assertEquals("a second later it goes", listOf(OutboxDelivery.Outcome.Delivered("fb_after_503")), flush(outbox))
        assertEquals(2, recorded().size)
        assertNull(OutboxDelivery.waitAskedFor(CatchDevError.Server(503, "60")))
        assertEquals(60_000L, OutboxDelivery.waitAskedFor(CatchDevError.Server(429, "60")))
    }

    // MARK: - A damaged wait file

    /** A wait file that won't read holds nothing, and the next 429 writes over it. */
    @Test
    fun aWaitFileThatWontReadIsIgnoredAndWrittenOver() {
        val outbox = FeedbackOutbox(root)
        queue(outbox, "with a wait file that won't read")
        File(root, FeedbackOutbox.RETRY_AFTER).writeText("{not json[")
        server.enqueue(rateLimited("60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        assertEquals(1, recorded().size)

        now += 30_000
        assertTrue("the new wait was written over it", flush(outbox).isEmpty())
        now += 31_000
        server.enqueue(ok("fb_written_over"))
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_written_over")), flush(outbox))
    }

    /** A folder where the wait file goes is reaped like any folder without a report: no stall, nothing thrown. */
    @Test
    fun aFolderWhereTheWaitFileGoesNeitherStallsNorThrows() {
        val outbox = FeedbackOutbox(root)
        queue(outbox, "with a folder where the wait file goes")
        File(root, FeedbackOutbox.RETRY_AFTER).mkdirs()
        server.enqueue(rateLimited("60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))
        assertTrue("the wait file is a file again", File(root, FeedbackOutbox.RETRY_AFTER).isFile)

        now += 1_000
        assertTrue("and its wait is obeyed", flush(outbox).isEmpty())
        now += 60_000
        server.enqueue(ok("fb_no_stall"))
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_no_stall")), flush(outbox))
    }

    /** A wait sends nothing, but the 30-day expiry still runs: a report that turns 30 days old goes, and says so. */
    @Test
    fun aReportThatTurnsThirtyDaysOldDuringAWaitStillExpires() {
        val evicted = mutableListOf<FeedbackOutbox.EvictedReport>()
        val outbox = FeedbackOutbox(root, onEvicted = { evicted += it })
        val old = FeedbackReport("almost 30 days old").apply {
            platform = "android"
            time = Timestamps.format(now - FeedbackOutbox.MAX_AGE_MS + 30_000)
        }
        assertTrue(outbox.enqueue(old, emptyList(), config().destination))
        server.enqueue(rateLimited("60"))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox))

        now += 45_000 // inside the wait, and past 30 days
        assertTrue(flush(outbox).isEmpty())
        assertEquals("expired during the wait, and said so", 1, evicted.size)
        assertEquals(0, outbox.count())
    }

    // MARK: - Helpers

    /** Start the SDK as an app does, against this test's server, run [block], then put it back. */
    private fun withTheSdkStarted(block: () -> Unit) {
        CatchDev.stopForTesting()
        CatchDev.start(ApplicationProvider.getApplicationContext<Context>(), "ck_test_key", "http://127.0.0.1:${server.port}")
        CatchDev.awaitOutboxIdleForTesting()
        try {
            block()
        } finally {
            CatchDev.reset()
            CatchDev.stopForTesting()
        }
    }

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

    /**
     * The server answers the first request 429 with `retry-after: 60`, and any after it at once,
     * so a request that should not have been made fails the test fast, not after a read timeout.
     */
    private fun firstRequestIsTold429() {
        server.dispatcher = object : Dispatcher() {
            private var answered = 0

            override fun dispatch(request: RecordedRequest): MockResponse =
                synchronized(this) { if (answered++ == 0) rateLimited("60") else ok("fb_too_soon") }
        }
    }

    /**
     * A report id the outbox can't hold: a file sits where its folder would go. A Send with it is
     * sent straight from memory, as when there is no room on disk, while the outbox root, and the
     * wait in it, can still be written.
     */
    private fun cannotBeSaved(reportId: String): String {
        File(root, reportId).apply {
            parentFile!!.mkdirs()
            writeText("in the way")
        }
        return reportId
    }

    private fun submit(message: String, attachments: List<PendingBlob> = emptyList(), reportId: String? = null): OutboxDelivery.Outcome {
        val done = CountDownLatch(1)
        var outcome: OutboxDelivery.Outcome? = null
        CatchDev.submit(message = message, attachments = attachments, reportId = reportId) {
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
