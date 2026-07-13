package dev.catchdev

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The offline outbox: persist-first, upload-then-fold-in-refs, ack-then-delete, permanent
 * rejection on a terminal 4xx (but NOT on a retryable one — 429/408/425/407), stay queued on
 * transport failure, replay without duplicating work, exactly one worker per entry, and bounded
 * by both an entry count and a byte budget.
 *
 * Robolectric (for `org.json` + a real `filesDir`) with a loopback `MockWebServer` — the same
 * wire/replay pattern as `ReporterWireTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedbackOutboxTest {
    private lateinit var server: MockWebServer
    private lateinit var root: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        root = FeedbackOutbox.defaultDirectory(context.filesDir)
        root.deleteRecursively()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        root.deleteRecursively()
    }

    // MARK: - Helpers

    private fun config() = Configuration("k", server.url("/").toString().trimEnd('/'))

    private fun outbox(maxEntries: Int = 50, maxBytes: Long = 50L * 1024 * 1024) =
        FeedbackOutbox(root, maxEntries, maxBytes)

    private fun delivery(outbox: FeedbackOutbox) =
        OutboxDelivery(outbox, FeedbackClient(boundaryProvider = { "B" }), AttachmentUploader())

    /**
     * Deliver one entry exactly the way `CatchDev.submit` does: own it, deliver it **by id** (the
     * worker re-reads it from disk — it is never handed an in-memory copy), release it.
     */
    private fun deliver(outbox: FeedbackOutbox, reportId: String): OutboxDelivery.Outcome {
        outbox.hold(reportId)
        return try {
            delivery(outbox).deliverHeld(reportId, config())
        } finally {
            outbox.release(reportId)
        }
    }

    private fun report(message: String = "Login is broken", time: String? = null) =
        FeedbackReport(message).apply {
            type = ReportType.BUG
            severity = Severity.BLOCKS
            platform = "android"
            sessionId = "ses_1"
            time?.let { this.time = it }
        }

    private fun screenshot(bytes: ByteArray = byteArrayOf(1, 2, 3, 4)) =
        PendingBlob(AttachmentKind.SCREENSHOT, "image/jpeg", "screenshot.jpg", annotated = true, data = bytes)

    private fun mint(key: String) =
        MockResponse().setResponseCode(200)
            .setBody("{\"uploadUrl\":\"${server.url("/put/$key")}\",\"key\":\"feedback/uploads/$key\"}")

    private fun entryDir(reportId: String) = File(root, reportId)

    /** Android's `org.json` escapes `/` as `\/` — still valid JSON, just noisy to assert on. */
    private fun unescaped(body: String) = body.replace("\\/", "/")

    private fun reportJson(reportId: String) = JSONObject(File(entryDir(reportId), "report.json").readText())

    // MARK: - 1. Persist first

    @Test
    fun enqueueWritesReportAndAttachmentBytesToDiskBeforeAnyNetworkCall() {
        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot(byteArrayOf(9, 8, 7)))))
        assertTrue(File(entryDir(report.reportId), "report.json").exists())
        assertArrayEqualsBytes(byteArrayOf(9, 8, 7), File(entryDir(report.reportId), "blobs/0.bin").readBytes())

        val meta = JSONObject(File(entryDir(report.reportId), "blobs/0.json").readText())
        assertEquals("screenshot", meta.getString("kind"))
        assertEquals("image/jpeg", meta.getString("contentType"))
        assertEquals("screenshot.jpg", meta.getString("filename"))
        assertTrue(meta.getBoolean("annotated"))

        // Nothing uploaded yet, so the persisted report carries no attachment refs...
        assertFalse(reportJson(report.reportId).has("attachments"))
        // ...and not a single request has been made.
        assertEquals(0, server.requestCount)

        // Reloaded from disk it round-trips: same id, same body, one pending blob.
        val reloaded = outbox.pending().single()
        assertEquals(report.reportId, reloaded.reportId)
        assertEquals("Login is broken", reloaded.report.message)
        assertEquals(ReportType.BUG, reloaded.report.type)
        assertEquals(Severity.BLOCKS, reloaded.report.severity)
        assertEquals(1, reloaded.blobs.size)
    }

    // MARK: - 2 + 3. Deliver, then ack-then-delete

    @Test
    fun deliverUploadsBlobsThenPostsReportAndDeletesEntryOnlyAfterTheAck() {
        server.enqueue(mint("abc"))
        server.enqueue(MockResponse().setResponseCode(200)) // the R2 PUT
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}"))

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot())))
        val outcome = deliver(outbox, report.reportId)

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), outcome)
        assertEquals("/api/v1/feedback/upload-url", server.takeRequest().path)
        assertEquals("PUT", server.takeRequest().method)

        val post = server.takeRequest()
        assertEquals("/api/v1/feedback/report", post.path)
        val body = unescaped(post.body.readUtf8())
        assertTrue("the uploaded ref rides along", body.contains("feedback/uploads/abc"))
        assertTrue(body.contains("name=\"reportId\"\r\n\r\n${report.reportId}"))

        // ACK-THEN-DELETE: the entry is gone only now.
        assertEquals(0, outbox.count())
        assertFalse(entryDir(report.reportId).exists())
    }

    // MARK: - 4. Permanent rejection

    @Test
    fun serverRejectionDeletesEntryAndSurfacesTheError() {
        server.enqueue(MockResponse().setResponseCode(413)) // payload too large — a permanent no

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, emptyList()))
        val outcome = deliver(outbox, report.reportId)

        assertTrue(outcome is OutboxDelivery.Outcome.Rejected)
        assertEquals(413, ((outcome as OutboxDelivery.Outcome.Rejected).error as CatchDevError.Server).status)
        assertEquals("retrying a permanent 4xx forever is pointless", 0, outbox.count())
        assertFalse(entryDir(report.reportId).exists())
    }

    @Test
    fun badApiKeyOnTheAttachmentMintAlsoDeletesTheEntry() {
        server.enqueue(MockResponse().setResponseCode(401))

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot())))
        val outcome = deliver(outbox, report.reportId)

        assertTrue(outcome is OutboxDelivery.Outcome.Rejected)
        assertEquals(0, outbox.count())
    }

    /**
     * Not every 4xx is a verdict on the report. A rate limit is the likeliest of all — the
     * reconnect flush fires every queued entry back-to-back — and it means "not now", not "no".
     * Deleting the entry would destroy a report the backend never stored, plus its only copy of
     * the user's screenshot.
     */
    @Test
    fun aRateLimitedReportStaysQueuedInsteadOfBeingDestroyed() {
        server.enqueue(MockResponse().setResponseCode(429)) // Too Many Requests — our own burst

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))

        assertEquals(OutboxDelivery.Outcome.Queued, deliver(outbox, report.reportId))
        assertEquals("a 429 is retryable, not a rejection", 1, outbox.count())
        assertArrayEqualsBytes(byteArrayOf(5, 5, 5), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
    }

    @Test
    fun onlyTerminal4xxCodesArePermanent() {
        // "Not now" — an edge/proxy condition or a rate limit, never the backend's verdict.
        for (status in listOf(407, 408, 425, 429)) {
            assertFalse("$status is retryable", OutboxDelivery.isPermanent(CatchDevError.Server(status)))
        }
        // The backend's permanent "no".
        for (status in listOf(400, 401, 403, 404, 413, 422)) {
            assertTrue("$status is permanent", OutboxDelivery.isPermanent(CatchDevError.Server(status)))
        }
        // Retryable by definition.
        assertFalse(OutboxDelivery.isPermanent(CatchDevError.Server(500)))
        assertFalse(OutboxDelivery.isPermanent(CatchDevError.Server(503)))
        assertFalse(OutboxDelivery.isPermanent(CatchDevError.Transport(RuntimeException("offline"))))
    }

    // MARK: - 5. Transport failure / offline

    @Test
    fun transportFailureKeepsTheEntryQueuedWithItsBytesIntact() {
        server.shutdown() // offline: the endpoint refuses every connection

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))
        val outcome = deliver(outbox, report.reportId)

        assertEquals("offline is a queue, not an error", OutboxDelivery.Outcome.Queued, outcome)
        assertEquals(1, outbox.count())
        assertArrayEqualsBytes(byteArrayOf(5, 5, 5), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
        assertFalse(reportJson(report.reportId).has("attachments"))
    }

    @Test
    fun serverErrorKeepsTheEntryQueuedForALaterFlush() {
        server.enqueue(MockResponse().setResponseCode(503))

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, emptyList()))
        assertEquals(OutboxDelivery.Outcome.Queued, deliver(outbox, report.reportId))
        assertEquals("a 5xx is retryable", 1, outbox.count())
    }

    // MARK: - 6. Replay is duplicate-safe

    @Test
    fun replayReusesTheReportIdAndSkipsAttachmentsAlreadyUploaded() {
        // First attempt: both hops of the upload land, then the report POST fails with a 5xx.
        server.enqueue(mint("abc"))
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(500))

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot())))
        assertEquals(OutboxDelivery.Outcome.Queued, deliver(outbox, report.reportId))
        assertEquals(3, server.requestCount)

        // The uploaded ref was folded into report.json and its blob dropped, so the retry has
        // nothing left to upload.
        val queued = outbox.pending().single()
        assertTrue(queued.blobs.isEmpty())
        assertFalse(File(entryDir(report.reportId), "blobs/0.bin").exists())
        assertEquals("feedback/uploads/abc", queued.report.attachments.single().key)

        // Replay (e.g. on reconnect): report POST only, same reportId — the server dedupes.
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_orig\"}"))
        var delivered: OutboxDelivery.Outcome? = null
        delivery(outbox).flush(config()) { delivered = it }

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_orig"), delivered)
        assertEquals("no second mint, no second PUT", 4, server.requestCount)
        repeat(3) { server.takeRequest() }
        val replay = server.takeRequest()
        assertEquals("/api/v1/feedback/report", replay.path)
        val body = unescaped(replay.body.readUtf8())
        assertTrue("the idempotency key never changes", body.contains("name=\"reportId\"\r\n\r\n${report.reportId}"))
        assertTrue(body.contains("feedback/uploads/abc"))
        assertEquals(0, outbox.count())
    }

    @Test
    fun flushDeliversEveryQueuedEntryOldestFirstAndStopsWhenStillOffline() {
        val outbox = outbox()
        val older = report("first", time = "2026-01-01T00:00:01.000Z")
        val newer = report("second", time = "2026-01-01T00:00:02.000Z")
        outbox.enqueue(older, emptyList())
        outbox.enqueue(newer, emptyList())

        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_a\"}"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_b\"}"))

        val outcomes = mutableListOf<OutboxDelivery.Outcome>()
        delivery(outbox).flush(config()) { outcomes += it }

        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_a"), OutboxDelivery.Outcome.Delivered("fb_b")), outcomes)
        assertTrue(server.takeRequest().body.readUtf8().contains("name=\"message\"\r\n\r\nfirst"))
        assertTrue(server.takeRequest().body.readUtf8().contains("name=\"message\"\r\n\r\nsecond"))
        assertEquals(0, outbox.count())
    }

    // MARK: - 6b. One live copy per report (the submit-vs-reconnect-flush race)

    /**
     * `CatchDev.submit` owns its entry BEFORE `enqueue` publishes `report.json`, so a
     * connectivity flush firing in that window cannot pick the entry up as well. Two workers on
     * one entry is not merely wasteful: each folds its uploaded attachment refs into its OWN
     * in-memory report, so the loser POSTs the report with `attachments: []` and then deletes
     * the entry that held the refs — the screenshot is orphaned in R2 and the report ships
     * without it, plus the backend sees the report twice and the host's listener fires twice.
     */
    @Test
    fun anEntryOwnedByASubmitIsInvisibleToAConcurrentFlush() {
        val outbox = outbox()
        val report = report()

        assertTrue("submit takes ownership first", outbox.hold(report.reportId))
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot()))) // ...and only then publishes it

        assertTrue("a held entry is nobody else's to deliver", outbox.pending().isEmpty())
        assertFalse("a second worker cannot take it", outbox.hold(report.reportId))

        val flushed = mutableListOf<OutboxDelivery.Outcome>()
        delivery(outbox).flush(config()) { flushed += it }

        assertTrue("the flush skipped it entirely", flushed.isEmpty())
        assertEquals("not one request was made behind the owner's back", 0, server.requestCount)
        assertEquals("and it is still queued, for its owner to deliver", 1, outbox.count())

        // Once the owner is done with it, it is a normal pending entry again.
        outbox.release(report.reportId)
        assertEquals(listOf(report.reportId), outbox.pending().map { it.reportId })
    }

    /**
     * The delivery worker re-reads the entry from disk instead of trusting an in-memory
     * [FeedbackOutbox.Entry] handed to it. A stale copy's `attachments` list is still empty, so
     * the report would ship with no attachment refs — and the entry that held them, the only
     * record of the upload, would then be deleted on the ack.
     */
    @Test
    fun deliveryReadsTheReportFromDiskNotFromAStaleInMemoryCopy() {
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot())))
        // The report object the caller still holds: no attachment refs, and it never gets any.
        assertTrue("the caller's copy has no refs", report.attachments.isEmpty())

        // Meanwhile the blob is uploaded and its reference folded into report.json (as a retry
        // that got as far as the R2 PUT, or a crash-and-replay, would leave it).
        val fresh = outbox.entry(report.reportId)!!
        outbox.markUploaded(
            fresh,
            fresh.blobs.single(),
            Attachment("feedback/uploads/abc", AttachmentKind.SCREENSHOT, "image/jpeg", 4, "screenshot.jpg", true),
        )

        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}"))
        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), deliver(outbox, report.reportId))

        val post = server.takeRequest()
        assertEquals("/api/v1/feedback/report", post.path)
        assertTrue(
            "the ref that landed while the caller held a stale copy still ships",
            unescaped(post.body.readUtf8()).contains("feedback/uploads/abc"),
        )
        assertEquals("no re-upload of a blob already in R2", 1, server.requestCount)
        assertEquals(0, outbox.count())
    }

    /** An entry evicted by the caps while its delivery was queued is a no-op, not a phantom send. */
    @Test
    fun deliveringAnEntryThatIsNoLongerOnDiskSendsNothing() {
        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, emptyList()))
        outbox.remove(report.reportId)

        assertEquals(OutboxDelivery.Outcome.Queued, deliver(outbox, report.reportId))
        assertEquals(0, server.requestCount)
    }

    // MARK: - 7. Caps

    @Test
    fun outboxIsCappedByEntryCountEvictingOldestFirst() {
        val outbox = outbox(maxEntries = 2)
        val oldest = report("1", time = "2026-01-01T00:00:01.000Z")
        val middle = report("2", time = "2026-01-01T00:00:02.000Z")
        val newest = report("3", time = "2026-01-01T00:00:03.000Z")
        outbox.enqueue(oldest, emptyList())
        outbox.enqueue(middle, emptyList())
        outbox.enqueue(newest, emptyList())

        assertEquals(2, outbox.count())
        assertEquals(listOf(middle.reportId, newest.reportId), outbox.pending().map { it.reportId })
        assertFalse(entryDir(oldest.reportId).exists())
    }

    @Test
    fun outboxIsCappedByTotalBytesEvictingOldestFirst() {
        val budget = 6_000L
        val outbox = outbox(maxBytes = budget)
        val ids = (1..4).map { index ->
            val entry = report("r$index", time = "2026-01-01T00:00:0$index.000Z")
            outbox.enqueue(entry, listOf(screenshot(ByteArray(2_000) { 7 })))
            entry.reportId
        }

        assertTrue("the byte budget is honored", outbox.totalBytes() <= budget)
        assertTrue("a big recording can't fill the disk", outbox.count() < 4)
        val kept = outbox.pending().map { it.reportId }
        assertEquals("the newest survives", ids.last(), kept.last())
        assertFalse("the oldest is evicted", entryDir(ids.first()).exists())
    }

    /** An entry a worker is mid-delivery on must survive a later enqueue's eviction sweep. */
    @Test
    fun anEntryBeingDeliveredIsNeverEvictedByTheCaps() {
        val outbox = outbox(maxEntries = 1)
        val inFlight = report("1", time = "2026-01-01T00:00:01.000Z")
        outbox.enqueue(inFlight, listOf(screenshot()))
        outbox.hold(inFlight.reportId) // a worker is uploading its blobs right now

        outbox.enqueue(report("2", time = "2026-01-01T00:00:02.000Z"), emptyList())

        assertTrue(
            "evicting it would strand the blobs the worker is uploading",
            entryDir(inFlight.reportId).exists(),
        )
        outbox.release(inFlight.reportId)
    }

    @Test
    fun anEntryBiggerThanTheWholeBudgetIsNotPersisted() {
        val outbox = outbox(maxBytes = 1_000)
        val report = report()
        assertFalse(outbox.enqueue(report, listOf(screenshot(ByteArray(2_000)))))
        assertEquals(0, outbox.count())
        assertFalse(entryDir(report.reportId).exists())
    }

    // MARK: - Robustness

    @Test
    fun aPartiallyWrittenEntryIsSkippedAndReaped() {
        val outbox = outbox()
        val report = report()
        outbox.enqueue(report, listOf(screenshot()))
        // Simulate a crash between the blob writes and the report.json rename.
        File(entryDir(report.reportId), "report.json").delete()

        assertEquals(0, outbox.count())
        assertFalse(entryDir(report.reportId).exists())
    }

    private fun assertArrayEqualsBytes(expected: ByteArray, actual: ByteArray) {
        assertTrue(
            "expected ${expected.toList()} but was ${actual.toList()}",
            expected.contentEquals(actual),
        )
    }
}
