package dev.catchdev

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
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
        root = FeedbackOutbox.defaultDirectory(context)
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

    // MARK: - 4b. An attachment hop is NOT the report's verdict

    /**
     * The report POST is the only hop whose permanent 4xx may delete the entry. A file the server
     * refuses for good (413 too large, unsupported type) costs the user THAT FILE — never their
     * typed message, their email, or the attachments that already uploaded. Deleting the entry
     * here would destroy all of it, identically on every retry.
     */
    @Test
    fun anAttachmentRejectedForGoodIsDroppedAndTheReportIsStillDelivered() {
        server.enqueue(MockResponse().setResponseCode(413)) // the mint says: too large, for good
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}")) // …report still lands

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot())))
        val outcome = deliver(outbox, report.reportId)

        assertEquals("the user's message is delivered, minus the rejected file", OutboxDelivery.Outcome.Delivered("fb_1"), outcome)
        assertEquals("/api/v1/feedback/upload-url", server.takeRequest().path)
        val post = server.takeRequest()
        assertEquals("/api/v1/feedback/report", post.path)
        val body = unescaped(post.body.readUtf8())
        assertTrue(body.contains("name=\"message\"\r\n\r\nLogin is broken"))
        assertFalse("the rejected attachment ships no reference", body.contains("name=\"attachments\""))
        assertEquals("delivered ⇒ the entry is gone", 0, outbox.count())
    }

    /** Only the offending blob is dropped: everything that already uploaded still ships. */
    @Test
    fun onlyTheRejectedAttachmentIsDroppedTheOthersStillShip() {
        server.enqueue(mint("ok")) // blob 0: minted...
        server.enqueue(MockResponse().setResponseCode(200)) // ...and PUT
        server.enqueue(MockResponse().setResponseCode(415)) // blob 1: unsupported type, for good
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}"))

        val outbox = outbox()
        val report = report()
        val good = screenshot(byteArrayOf(1, 1, 1))
        val refused = PendingBlob(AttachmentKind.FILE, "application/x-exe", "bad.exe", annotated = false, data = byteArrayOf(2, 2))
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(good, refused)))

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), deliver(outbox, report.reportId))

        repeat(3) { server.takeRequest() }
        val body = unescaped(server.takeRequest().body.readUtf8())
        assertTrue("the accepted attachment's ref rides along", body.contains("feedback/uploads/ok"))
        assertFalse("the refused one does not", body.contains("bad.exe"))
        assertEquals(0, outbox.count())
    }

    /** A 4xx on the R2 PUT itself (not the mint) is the same story: drop the blob, keep going. */
    @Test
    fun anAttachmentRejectedOnTheR2PutIsDroppedAndTheReportIsStillDelivered() {
        server.enqueue(mint("abc"))
        server.enqueue(MockResponse().setResponseCode(403)) // R2 refuses the PUT for good
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}"))

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot())))

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), deliver(outbox, report.reportId))
        assertFalse("the blob's bytes are gone — retrying it would fail identically", File(entryDir(report.reportId), "blobs/0.bin").exists())
        assertEquals(0, outbox.count())
    }

    /**
     * A *retryable* attachment failure is the opposite: the bytes are still good, the network
     * isn't. Keep the entry AND the blob and try the whole thing again later.
     */
    @Test
    fun aRetryableAttachmentFailureKeepsTheEntryAndTheBlob() {
        server.enqueue(MockResponse().setResponseCode(503)) // the mint is having a bad day

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))

        assertEquals(OutboxDelivery.Outcome.Queued, deliver(outbox, report.reportId))
        assertEquals("the report was never even POSTed", 1, server.requestCount)
        assertEquals(1, outbox.count())
        assertArrayEqualsBytes(byteArrayOf(5, 5, 5), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
    }

    /** A bad API key is a verdict on the REPORT — the mint's 401 doesn't delete anything; the POST's does. */
    @Test
    fun badApiKeyDeletesTheEntryOnTheReportPostNotOnTheAttachmentHop() {
        server.enqueue(MockResponse().setResponseCode(401)) // mint: rejected → drop that blob...
        server.enqueue(MockResponse().setResponseCode(401)) // report POST: the actual verdict

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot())))
        val outcome = deliver(outbox, report.reportId)

        assertTrue(outcome is OutboxDelivery.Outcome.Rejected)
        assertEquals(401, ((outcome as OutboxDelivery.Outcome.Rejected).error as CatchDevError.Server).status)
        assertEquals("the report was still attempted", 2, server.requestCount)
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

    /**
     * `flush` must deliver each entry by **re-reading it under its hold**, never the `pending()`
     * snapshot it started from: delivering the entries ahead of one takes seconds, during which
     * that entry can advance on disk (a reference folded in, a blob's bytes dropped). Sending the
     * snapshot would POST the report with an empty `attachments` list and then ack-delete the
     * entry that held the reference — the user's screenshot orphaned in R2, the report shipped
     * without it.
     */
    @Test
    fun flushRereadsEachEntryUnderItsHoldRatherThanSendingTheStaleSnapshot() {
        val outbox = outbox()
        val first = report("first", time = "2026-01-01T00:00:01.000Z")
        val second = report("second", time = "2026-01-01T00:00:02.000Z")
        assertTrue(outbox.enqueue(first, emptyList()))
        assertTrue(outbox.enqueue(second, listOf(screenshot())))

        // While the FIRST entry is on the wire, the second advances on disk exactly as an
        // in-flight upload advances it — after flush() took its snapshot of it.
        server.dispatcher = object : Dispatcher() {
            private var seen = 0

            override fun dispatch(request: RecordedRequest): MockResponse {
                if (++seen == 1) {
                    outbox.markUploaded(
                        second.reportId,
                        blobIndex = 0,
                        attachment = Attachment("feedback/uploads/late", AttachmentKind.SCREENSHOT, "image/jpeg", 4, "screenshot.jpg", true),
                    )
                }
                return MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_$seen\"}")
            }
        }

        val outcomes = mutableListOf<OutboxDelivery.Outcome>()
        delivery(outbox).flush(config()) { outcomes += it }

        assertEquals(
            listOf(OutboxDelivery.Outcome.Delivered("fb_1"), OutboxDelivery.Outcome.Delivered("fb_2")),
            outcomes,
        )
        server.takeRequest() // the first report
        val body = unescaped(server.takeRequest().body.readUtf8())
        assertTrue("the ref that landed mid-flush still ships", body.contains("feedback/uploads/late"))
        assertEquals("and its bytes are not uploaded a second time", 2, server.requestCount)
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

        // Meanwhile the blob is uploaded and its receipt written (as a retry that got as far as
        // the R2 PUT, or a crash-and-replay, would leave it).
        outbox.markUploaded(
            report.reportId,
            blobIndex = 0,
            attachment = Attachment("feedback/uploads/abc", AttachmentKind.SCREENSHOT, "image/jpeg", 4, "screenshot.jpg", true),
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

    /**
     * A single entry bigger than the whole byte budget is KEPT, not refused. Refusing it (which
     * this outbox used to do) means an offline user with one big recording loses the report
     * outright — the exact failure the outbox exists to prevent — and it diverged from the Apple
     * SDK, which keeps it. The byte budget only ever evicts while MORE THAN ONE entry remains, so
     * an oversized report can never be the reason the queue empties itself.
     */
    @Test
    fun anEntryBiggerThanTheWholeBudgetIsKeptRatherThanLost() {
        val outbox = outbox(maxBytes = 1_000)
        val report = report()

        assertTrue("an oversized lone report is still durable", outbox.enqueue(report, listOf(screenshot(ByteArray(2_000)))))
        assertEquals(1, outbox.count())
        assertTrue(entryDir(report.reportId).exists())
        assertEquals("with its bytes intact, ready to deliver", 2_000, File(entryDir(report.reportId), "blobs/0.bin").length().toInt())
    }

    /** ...but it does not get to cannibalise the queue either: with a peer present, oldest-first wins. */
    @Test
    fun anOversizedEntryIsEvictedOnceAnotherEntryNeedsTheBudget() {
        val outbox = outbox(maxBytes = 1_000)
        val oversized = report("1", time = "2026-01-01T00:00:01.000Z")
        val newer = report("2", time = "2026-01-01T00:00:02.000Z")

        assertTrue(outbox.enqueue(oversized, listOf(screenshot(ByteArray(2_000)))))
        assertTrue(outbox.enqueue(newer, emptyList()))

        assertEquals(listOf(newer.reportId), outbox.pending().map { it.reportId })
        assertFalse("the oldest goes first, oversized or not", entryDir(oversized.reportId).exists())
    }

    /**
     * The entry just enqueued is never the eviction victim, even when it alone blows the budget —
     * **and it does not get to take the others down with it either.**
     *
     * This is the byte cap's "floor" rule, and it is exactly Apple's
     * (`enforceCapacityLocked`'s `guard floor <= maxBytes`): when the bytes that must survive no
     * matter what (the entry being enqueued, plus any a worker is mid-delivery on) ALREADY exceed
     * the budget, evicting everything else could never bring the outbox under it. So the byte cap
     * steps aside entirely rather than destroying the user's other reports for zero benefit.
     * Without it, one 60 MB recording silently wiped every other queued report and the outbox was
     * still 60 MB over budget afterwards.
     */
    @Test
    fun anOversizedNewEntryDoesNotCannibaliseTheReportsAlreadyQueued() {
        val outbox = outbox(maxBytes = 1_000)
        val older = report("1", time = "2026-01-01T00:00:01.000Z")
        val oversized = report("2", time = "2026-01-01T00:00:02.000Z")
        assertTrue(outbox.enqueue(older, emptyList()))
        assertTrue(outbox.enqueue(oversized, listOf(screenshot(ByteArray(2_000)))))

        assertEquals(
            "evicting the older report could not get us under the budget — so it is kept",
            listOf(older.reportId, oversized.reportId),
            outbox.pending().map { it.reportId },
        )
        assertTrue(entryDir(older.reportId).exists())
    }

    /** Same floor rule when the oversized entry is the one a worker is mid-delivery on. */
    @Test
    fun anOversizedEntryBeingDeliveredDoesNotCannibaliseTheReportsAlreadyQueued() {
        val outbox = outbox(maxBytes = 1_000)
        val inFlight = report("1", time = "2026-01-01T00:00:01.000Z")
        val queued = report("2", time = "2026-01-01T00:00:02.000Z")
        assertTrue(outbox.enqueue(inFlight, listOf(screenshot(ByteArray(2_000)))))
        outbox.hold(inFlight.reportId) // a worker is uploading its blob right now
        assertTrue(outbox.enqueue(queued, emptyList()))

        assertTrue("the held entry is never evicted", entryDir(inFlight.reportId).exists())
        assertTrue("...and it does not get to destroy its neighbour either", entryDir(queued.reportId).exists())
        outbox.release(inFlight.reportId)
    }

    /**
     * The COUNT cap keeps working even when an oversized entry has switched the byte cap off —
     * the floor rule suspends the byte budget, not the whole capacity sweep. (Apple's
     * `testCountCapStillEvictsWhenAnOversizedEntryDisablesTheByteCap`, same expectation.)
     */
    @Test
    fun theCountCapStillEvictsWhenAnOversizedEntryDisablesTheByteCap() {
        val outbox = outbox(maxEntries = 2, maxBytes = 100)
        val a = report("a", time = "2026-01-01T00:00:01.000Z")
        val b = report("b", time = "2026-01-01T00:00:02.000Z")
        val big = report("big", time = "2026-01-01T00:00:03.000Z")
        assertTrue(outbox.enqueue(a, listOf(screenshot(ByteArray(50)))))
        assertTrue(outbox.enqueue(b, listOf(screenshot(ByteArray(50)))))
        assertTrue(outbox.enqueue(big, listOf(screenshot(ByteArray(500)))))

        assertEquals(
            "the count cap evicts the oldest; the byte cap stands down",
            listOf(b.reportId, big.reportId),
            outbox.pending().map { it.reportId },
        )
    }

    // MARK: - 8. The queue is never backed up off-device

    /**
     * The outbox holds the user's unsent feedback text, their email, screenshots of whatever
     * screen they were on, and screen recordings. Everything under `filesDir` is swept up by
     * Android Auto Backup (→ the user's Google Drive) and by Device-to-Device transfer by
     * default, so a queued report would leave the device before it was ever delivered.
     * `noBackupFilesDir` is excluded from both, with no manifest change and no cooperation from
     * the host app. (The Apple SDK sets `isExcludedFromBackup` on the same directory.)
     */
    @Test
    fun theOutboxIsRootedOutsideTheBackedUpFilesDir() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = FeedbackOutbox.defaultDirectory(context)

        assertTrue(
            "the outbox must live under noBackupFilesDir",
            directory.absolutePath.startsWith(context.noBackupFilesDir.absolutePath + File.separator),
        )
        assertFalse(
            "Auto Backup + D2D transfer copy everything under filesDir off the device",
            directory.absolutePath.startsWith(context.filesDir.absolutePath + File.separator),
        )
    }

    /** An upgrade must not abandon (or keep backing up) reports an older SDK queued in filesDir. */
    @Test
    fun anOutboxLeftInFilesDirByAnOlderSdkIsMovedNotAbandoned() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacy = FeedbackOutbox.legacyDirectory(context)
        legacy.deleteRecursively()
        val previousRelease = FeedbackOutbox(legacy)
        val report = report("queued before the upgrade")
        assertTrue(previousRelease.enqueue(report, listOf(screenshot(byteArrayOf(4, 2)))))

        FeedbackOutbox.migrateLegacyDirectory(context)

        val queued = outbox().pending()
        assertEquals("the queued report survives the move", listOf(report.reportId), queued.map { it.reportId })
        assertEquals("queued before the upgrade", queued.single().report.message)
        assertArrayEqualsBytes(byteArrayOf(4, 2), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
        assertFalse("and the backed-up copy is gone", legacy.exists())

        FeedbackOutbox.migrateLegacyDirectory(context) // idempotent: a no-op once there is nothing to move
        assertEquals(1, outbox().count())
    }

    // MARK: - 6c. Bytes are never destroyed without a receipt in hand

    /**
     * A blob whose bytes cannot be READ (an FS hiccup, credential-encrypted storage on a
     * direct-boot device, or — most likely of all — an `OutOfMemoryError` allocating the ByteArray
     * for a 25 MB attachment on a host already near its heap cap) is a **transient** failure.
     *
     * The outbox used to answer it by deleting the blob and POSTing the report without it; the
     * 2xx ack then deleted the entry and the user's evidence was gone for good, while the host was
     * told the report had been delivered successfully. Missing bytes may only be treated as
     * "already uploaded" when the outbox can PROVE it with a receipt. Without one: stay queued,
     * keep everything, retry.
     */
    @Test
    fun aBlobWhoseBytesCannotBeReadIsRetriedNotDestroyed() {
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))
        val bytes = File(entryDir(report.reportId), "blobs/0.bin")
        bytes.setReadable(false)
        // A JVM running as root ignores the permission bit — then there is nothing to test here.
        assumeFalse("could not make the blob unreadable", bytes.canRead())

        assertEquals("unreadable ≠ uploaded: keep everything and retry", OutboxDelivery.Outcome.Queued, deliver(outbox, report.reportId))
        assertEquals("the report must NOT be POSTed without its evidence", 0, server.requestCount)
        assertEquals(1, outbox.count())
        assertTrue("the bytes are still there, waiting for a retry", bytes.exists())
        assertNull("and nothing was recorded as uploaded", outbox.uploadedAttachment(report.reportId, 0))

        // The condition passes (memory freed up, storage unlocked) → the retry delivers it whole.
        bytes.setReadable(true)
        server.enqueue(mint("abc"))
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}"))

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), deliver(outbox, report.reportId))
        repeat(2) { server.takeRequest() }
        assertTrue(
            "the attachment the transient failure nearly destroyed ships with the report",
            unescaped(server.takeRequest().body.readUtf8()).contains("feedback/uploads/abc"),
        )
        assertEquals(0, outbox.count())
    }

    /**
     * An upload is recorded in exactly ONE place — the blob's receipt (`blobs/<n>.json`) — and the
     * bytes are deleted only after it lands. If the receipt cannot be written (disk full), NOTHING
     * is dropped: the bytes are the only copy of the user's evidence and the retry re-uploads them
     * (one orphan in R2 at worst). And it must not THROW: this runs on a background executor, where
     * an escaping IOException kills the host process and strands the reporter on its
     * un-dismissable "Sending report…" overlay forever.
     */
    @Test
    fun markUploadedKeepsTheBytesAndNeverThrowsWhenTheReceiptCannotBeWritten() {
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))
        val blobs = File(entryDir(report.reportId), "blobs")
        blobs.setWritable(false)
        assumeFalse("could not make the blob directory read-only", blobs.canWrite())

        try {
            // Must not throw — ENOSPC/EACCES here used to escape all the way out of the executor.
            outbox.markUploaded(
                report.reportId,
                blobIndex = 0,
                attachment = Attachment("feedback/uploads/abc", AttachmentKind.SCREENSHOT, "image/jpeg", 3),
            )

            assertNull("no receipt was written...", outbox.uploadedAttachment(report.reportId, 0))
            assertArrayEqualsBytes(
                byteArrayOf(5, 5, 5),
                File(entryDir(report.reportId), "blobs/0.bin").readBytes(),
            )
            assertEquals("...so the blob is still pending, exactly as it was", 1, outbox.entry(report.reportId)!!.blobs.size)
        } finally {
            blobs.setWritable(true)
        }
    }

    /**
     * The same disk failure, end to end: a delivery whose receipt cannot be written still returns
     * an [OutboxDelivery.Outcome] instead of throwing out of the worker. Before the receipt model
     * this call rewrote `report.json` and the `IOException` escaped `deliver()` → the reporter's
     * modal overlay never cleared and `OnFeedbackSentListener` never fired at all.
     */
    @Test
    fun aDeliveryWhoseReceiptCannotBeWrittenStillReturnsAnOutcome() {
        server.enqueue(mint("abc"))
        server.enqueue(MockResponse().setResponseCode(200)) // the R2 PUT lands...
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}"))

        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot())))
        val blobs = File(entryDir(report.reportId), "blobs")
        blobs.setWritable(false) // ...but the receipt cannot be recorded: no space left on device
        assumeFalse("could not make the blob directory read-only", blobs.canWrite())

        try {
            assertEquals(
                "the user's report is still delivered, and the caller still hears about it",
                OutboxDelivery.Outcome.Delivered("fb_1"),
                deliver(outbox, report.reportId),
            )
            repeat(2) { server.takeRequest() }
            assertTrue(
                "the attachment that DID reach R2 still rides along",
                unescaped(server.takeRequest().body.readUtf8()).contains("feedback/uploads/abc"),
            )
        } finally {
            blobs.setWritable(true)
        }
    }

    /**
     * A crash between writing a receipt and deleting the bytes leaves both on disk. The receipt is
     * the authority: the bytes are reaped and the blob is never uploaded a second time.
     */
    @Test
    fun bytesLeftBehindByACrashAfterTheReceiptAreReapedNotReUploaded() {
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot())))
        outbox.markUploaded(
            report.reportId,
            blobIndex = 0,
            attachment = Attachment("feedback/uploads/abc", AttachmentKind.SCREENSHOT, "image/jpeg", 4),
        )
        // The bytes reappear, as a crash between the receipt write and their deletion would leave them.
        File(entryDir(report.reportId), "blobs/0.bin").writeBytes(byteArrayOf(1, 2, 3, 4))

        val entry = outbox.entry(report.reportId)!!
        assertTrue("a blob with a receipt is not pending", entry.blobs.isEmpty())
        assertEquals("feedback/uploads/abc", entry.report.attachments.single().key)

        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\"}"))
        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), deliver(outbox, report.reportId))
        assertEquals("no second mint, no second PUT", 1, server.requestCount)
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
