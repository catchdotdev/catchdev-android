package dev.catchdev

import android.content.Context
import android.util.Log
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
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The offline outbox: persist-first, upload-then-fold-in-refs, ack-then-delete, permanent
 * rejection on a terminal 4xx from the REPORT POST (but NOT on a retryable one —
 * 429/408/425/407), stay queued on transport failure, replay without duplicating work, exactly
 * one worker per entry, and bounded by both an entry count and a byte budget.
 *
 * Attachments: every failure is retryable, the report is POSTed anyway, an incomplete delivery
 * keeps the entry, and the SDK gives up only after 5 attempts that reached the backend AND once
 * the report is 7 days old.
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

    /** Queue for the configuration these tests deliver under, the way `CatchDev.submit` does. */
    private fun FeedbackOutbox.enqueue(report: FeedbackReport, blobs: List<PendingBlob>) =
        enqueue(report, blobs, config().destination)

    private fun outbox(
        maxEntries: Int = 50,
        maxBytes: Long = 50L * 1024 * 1024,
        onEvicted: (FeedbackOutbox.EvictedReport) -> Unit = {},
    ) = FeedbackOutbox(root, maxEntries, maxBytes, onEvicted)

    private fun delivery(outbox: FeedbackOutbox, clock: () -> Long = System::currentTimeMillis) =
        OutboxDelivery(outbox, FeedbackClient(boundaryProvider = { "B" }), AttachmentUploader(), clock)

    /**
     * Deliver one entry exactly the way `CatchDev.submit` does: own it, deliver it **by id** (the
     * worker re-reads it from disk — it is never handed an in-memory copy), release it.
     */
    private fun deliver(
        outbox: FeedbackOutbox,
        reportId: String,
        clock: () -> Long = System::currentTimeMillis,
    ): OutboxDelivery.Outcome {
        outbox.hold(reportId)
        return try {
            delivery(outbox, clock).deliverHeld(reportId, config())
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

    private fun daysAgo(days: Int) = Timestamps.format(System.currentTimeMillis() - days * DAY_MS)

    private fun secondsAgo(seconds: Int) = Timestamps.format(System.currentTimeMillis() - seconds * 1000L)

    private fun ok(id: String, stored: Int? = null) =
        MockResponse().setResponseCode(200)
            .setBody(if (stored == null) "{\"id\":\"$id\"}" else "{\"id\":\"$id\",\"attachments\":$stored}")

    /**
     * Route by path rather than queue order, so a test can run many delivery attempts: every mint
     * hands out a fresh key (`k1`, `k2`, … — as the backend does), [put] answers the n-th R2 PUT
     * and [report] the n-th report POST.
     */
    private fun route(
        put: (Int) -> MockResponse = { MockResponse().setResponseCode(200) },
        report: (Int) -> MockResponse = { ok("fb_1") },
    ) {
        server.dispatcher = object : Dispatcher() {
            private var mints = 0
            private var puts = 0
            private var posts = 0

            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
                val path = request.path.orEmpty()
                when {
                    path == "/api/v1/feedback/upload-url" -> mint("k${++mints}")
                    path.startsWith("/put/") -> put(++puts)
                    path == "/api/v1/feedback/report" -> report(++posts)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    /** Every request the server has received and nobody has taken yet, in order. */
    private fun recorded(): List<RecordedRequest> =
        generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.toList()

    private fun warnings() = ShadowLog.getLogsForTag("CatchDev").filter { it.type == Log.WARN }.map { it.msg }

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

    // MARK: - 1b. A report keeps the traces it was written in

    /**
     * Sent later from the queue, in another trace or another process, a report still names the
     * trace of the screen it was written on, and each breadcrumb the trace of its visit.
     */
    @Test
    fun aQueuedReportKeepsItsTraceAndItsBreadcrumbsTraces() {
        server.enqueue(ok("fb_1"))
        val outbox = outbox()
        val report = report().apply {
            traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
            breadcrumbs = listOf(
                Breadcrumb("Home", "2026-12-17T10:00:00.000Z", "0af7651916cd43dd8448eb211c80319c"),
                Breadcrumb("Cart", "2026-12-17T10:00:05.000Z", "4bf92f3577b34da6a3ce929d0e0e4736"),
            )
        }
        assertTrue(outbox.enqueue(report, emptyList()))
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", reportJson(report.reportId).getString("traceId"))

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), deliver(outbox, report.reportId))
        val body = unescaped(server.takeRequest().body.readUtf8())
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", field(body, "traceId"))
        val crumbs = JSONObject(field(body, "meta")).getJSONArray("catchdev.breadcrumbs")
        assertEquals(
            listOf("0af7651916cd43dd8448eb211c80319c", "4bf92f3577b34da6a3ce929d0e0e4736"),
            List(crumbs.length()) { crumbs.getJSONObject(it).getString("traceId") },
        )
    }

    /** What 0.2.7 and earlier queued has no trace: it is delivered all the same, and names none. */
    @Test
    fun aReportQueuedBeforeTracesIsStillDelivered() {
        server.enqueue(ok("fb_old"))
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, emptyList()))
        File(entryDir(report.reportId), "report.json").writeText( // as 0.2.7 wrote it
            """{"message":"Login is broken","type":"bug","reportId":"${report.reportId}","time":"${report.time}",""" +
                """"sdk":"catchdev-android","sdkVersion":"0.2.7","severity":"blocks","platform":"android",""" +
                """"screenName":"Cart","sessionId":"ses_1","breadcrumbs":[""" +
                """{"screen":"Home","time":"2026-12-16T10:00:00.000Z"},{"screen":"Cart","time":"2026-12-16T10:00:05.000Z"}]}""",
        )

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_old"), deliver(outbox, report.reportId))
        val body = unescaped(server.takeRequest().body.readUtf8())
        assertFalse(body.contains("name=\"traceId\""))
        assertEquals("Cart", field(body, "screenName"))
        val crumbs = JSONObject(field(body, "meta")).getJSONArray("catchdev.breadcrumbs")
        assertEquals(listOf("Home", "Cart"), List(crumbs.length()) { crumbs.getJSONObject(it).getString("screen") })
        assertFalse(crumbs.getJSONObject(0).has("traceId") || crumbs.getJSONObject(1).has("traceId"))
        assertEquals(0, outbox.count())
    }

    /** One text field of a multipart report (this suite's boundary is `B`). */
    private fun field(body: String, name: String): String {
        val marker = "name=\"$name\"\r\n\r\n"
        assertTrue("the report has a $name field", body.contains(marker))
        return body.substringAfter(marker).substringBefore("\r\n--B")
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

    // MARK: - 3b. At most 10 attachments

    private fun file(n: Int) = PendingBlob(AttachmentKind.FILE, "text/plain", "f$n.txt", annotated = false, data = byteArrayOf(n.toByte()))

    /**
     * The backend keeps only the first 10 attachment references, the screenshot among them.
     * Whatever path hands the outbox more, the entry keeps 10, screenshot first; each extra is
     * dropped with a warning, and the delivery completes without waiting for them.
     */
    @Test
    fun anEntryNeverHoldsMoreThanTenAttachmentsAndDeliveryDoesNotWaitForTheRest() {
        route(report = { ok("fb_1", stored = 10) })
        val outbox = outbox()
        val report = report()
        val shot = screenshot()

        assertTrue(outbox.enqueue(report, (1..11).map { file(it) } + shot))

        val entry = outbox.entry(report.reportId)!!
        assertEquals(10, entry.blobs.size)
        assertEquals("the screenshot is kept, and kept first", AttachmentKind.SCREENSHOT, entry.blobs.first().kind)
        assertEquals("one warning per dropped attachment", 2, warnings().count { it.contains("has more than 10 attachments: dropped a file attachment") })

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), deliver(outbox, report.reportId))
        val requests = recorded()
        assertEquals(10, requests.count { it.path == "/api/v1/feedback/upload-url" })
        val listed = Regex("feedback/uploads/k\\d+").findAll(unescaped(requests.last().body.readUtf8())).count()
        assertEquals("the report lists exactly 10 references", 10, listed)
        assertEquals(0, outbox.count())
    }

    /** An entry restored from disk with more than 10 (written before the cap) is trimmed on read. */
    @Test
    fun aRestoredEntryWithMoreThanTenAttachmentsIsTrimmedWhenReadBack() {
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot()) + (1..9).map { file(it) }))
        val blobs = File(entryDir(report.reportId), "blobs")
        for (index in 10..11) { // as an older SDK would have left them
            File(blobs, "9.bin").copyTo(File(blobs, "$index.bin"))
            File(blobs, "9.json").copyTo(File(blobs, "$index.json"))
        }
        assertTrue(warnings().isEmpty())

        val entry = outbox.entry(report.reportId)!!

        assertEquals((0..9).toList(), entry.blobs.map { it.index })
        assertFalse("the extras are gone from disk", File(blobs, "10.json").exists() || File(blobs, "11.bin").exists())
        assertEquals(2, warnings().size)
        assertEquals("and stay gone: no warning the second time", 10, outbox.entry(report.reportId)!!.blobs.size)
        assertEquals(2, warnings().size)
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

    // MARK: - 4b. An attachment failure is never final

    /**
     * Any attachment failure is retryable — this 413 from the mint included. A 4xx from the
     * attachment path can be the backend's fault (the presigned URL it minted), which a deploy
     * fixes, while the bytes on disk are the user's only copy. The report is POSTed anyway, so
     * its text reaches the dashboard now, and the entry stays for the next flush.
     */
    @Test
    fun anAttachmentRefusedByTheMintStaysPendingAndTheReportStillLands() {
        server.enqueue(MockResponse().setResponseCode(413)) // the mint refuses...
        server.enqueue(ok("fb_1")) // ...and the report still lands

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))

        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId))
        assertEquals("/api/v1/feedback/upload-url", server.takeRequest().path)
        val body = unescaped(server.takeRequest().body.readUtf8())
        assertTrue("the text is delivered right away", body.contains("name=\"message\"\r\n\r\nLogin is broken"))
        assertFalse("with no reference to the missing upload", body.contains("name=\"attachments\""))
        assertEquals("not delivered ⇒ still queued", 1, outbox.count())
        assertArrayEqualsBytes(byteArrayOf(5, 5, 5), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
        assertEquals("one real attempt counted", 1, outbox.incompleteAttempts(report.reportId))
    }

    /** One failing blob holds back nothing else: what uploaded ships, and only the failure waits. */
    @Test
    fun aFailedAttachmentDoesNotHoldBackTheOnesThatUploaded() {
        server.enqueue(mint("ok")) // blob 0: minted...
        server.enqueue(MockResponse().setResponseCode(200)) // ...and PUT
        server.enqueue(MockResponse().setResponseCode(415)) // blob 1: refused
        server.enqueue(ok("fb_1", stored = 1))

        val outbox = outbox()
        val report = report()
        val good = screenshot(byteArrayOf(1, 1, 1))
        val refused = PendingBlob(AttachmentKind.FILE, "application/x-exe", "bad.exe", annotated = false, data = byteArrayOf(2, 2))
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(good, refused)))

        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId))
        repeat(3) { server.takeRequest() }
        assertTrue("the uploaded ref rides along", unescaped(server.takeRequest().body.readUtf8()).contains("feedback/uploads/ok"))
        val queued = outbox.entry(report.reportId)!!
        assertEquals("only the refused blob is still pending", listOf(1), queued.blobs.map { it.index })
        assertEquals("feedback/uploads/ok", queued.report.attachments.single().key)
    }

    /**
     * The R2 PUT returns 403 — the failure dbd4f4f made common (a checksum the presigned URL
     * should never have carried). It used to drop the screenshot for good. Now the next attempt
     * mints a FRESH upload URL (a re-POST never hands one back), the PUT lands, and the re-POST
     * carries it under the same reportId: the backend dedupes and stores the new attachment.
     */
    @Test
    fun a403OnTheR2PutIsRetriedAndTheNextAttemptDeliversIt() {
        route(
            put = { n -> MockResponse().setResponseCode(if (n == 1) 403 else 200) },
            report = { n -> ok("fb_1", stored = n - 1) }, // 0 stored after the 403, 1 after the retry
        )
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot())))

        val failedAt = System.currentTimeMillis()
        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId) { failedAt })
        val outcomes = mutableListOf<OutboxDelivery.Outcome>()
        // The next flush past the first backoff step (60 s).
        delivery(outbox) { failedAt + 61_000 }.flush(config()) { outcomes += it }

        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_1")), outcomes)
        val requests = recorded()
        assertEquals(
            listOf("/api/v1/feedback/upload-url", "/put/k1", "/api/v1/feedback/report", "/api/v1/feedback/upload-url", "/put/k2", "/api/v1/feedback/report"),
            requests.map { it.path },
        )
        val posts = requests.filter { it.path == "/api/v1/feedback/report" }.map { unescaped(it.body.readUtf8()) }
        assertTrue("same idempotency key both times", posts.all { it.contains("name=\"reportId\"\r\n\r\n${report.reportId}") })
        assertFalse(posts[0].contains("feedback/uploads/"))
        assertTrue("the retry lists the freshly minted key", posts[1].contains("feedback/uploads/k2"))
        assertEquals("complete ⇒ the entry is gone", 0, outbox.count())
    }

    /** A 5xx from the mint is the same story: the report lands, the blob waits. */
    @Test
    fun aMintServerErrorKeepsTheBlobButStillPostsTheReport() {
        server.enqueue(MockResponse().setResponseCode(503)) // the mint is having a bad day
        server.enqueue(ok("fb_1"))

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))

        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId))
        assertEquals("the report was POSTed after the failed mint", 2, server.requestCount)
        assertEquals(1, outbox.count())
        assertArrayEqualsBytes(byteArrayOf(5, 5, 5), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
    }

    /**
     * A network error on the attachment while the API itself answers (R2 unreachable, a blocked
     * host). It's a real attempt — the report POST proved the device is online — so it counts.
     */
    @Test
    fun anUnreachableUploadHostKeepsTheBlobAndCountsAnAttempt() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("{\"uploadUrl\":\"http://127.0.0.1:1/put/x\",\"key\":\"feedback/uploads/x\"}"), // nothing listens there
        )
        server.enqueue(ok("fb_1"))

        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))

        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId))
        assertEquals("mint + report; the PUT never reached a server", 2, server.requestCount)
        assertArrayEqualsBytes(byteArrayOf(5, 5, 5), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
        assertEquals(1, outbox.incompleteAttempts(report.reportId))
    }

    /**
     * The upload "landed" but the backend didn't store the reference (its HEAD found nothing, or
     * R2 refused the HEAD). The response's `attachments` count says so. The bytes are already
     * gone — their receipt is the proof of upload — so the retry is a re-POST alone, which makes
     * the backend verify the key again.
     */
    @Test
    fun aReferenceTheServerDidNotStoreIsRePostedNotReUploaded() {
        route(report = { n -> ok("fb_1", stored = if (n == 1) 0 else 1) })
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot())))

        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId))
        assertEquals(OutboxDelivery.Outcome.Delivered("fb_1"), deliver(outbox, report.reportId))

        assertEquals(
            "no second mint, no second PUT",
            listOf("/api/v1/feedback/upload-url", "/put/k1", "/api/v1/feedback/report", "/api/v1/feedback/report"),
            recorded().map { it.path },
        )
        assertEquals(0, outbox.count())
    }

    /**
     * Giving up needs BOTH 5 attempts that reached the backend AND a report at least 7 days old.
     * Then it is loud: one warning per missing attachment (debug logging is off here), the entry
     * goes, and the outcome is a failure that still carries the report's id on the backend.
     */
    @Test
    fun anOldReportGivesUpOnTheFifthAttemptAndSaysSo() {
        route(put = { MockResponse().setResponseCode(403) }, report = { ok("fb_1", stored = 0) })
        val outbox = outbox()
        val report = report(time = daysAgo(8))
        assertTrue(outbox.enqueue(report, listOf(screenshot())))

        repeat(4) { attempt ->
            assertEquals("attempt ${attempt + 1}", OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId))
        }
        assertTrue("nothing given up yet", warnings().isEmpty())

        val outcome = deliver(outbox, report.reportId) as OutboxDelivery.Outcome.Rejected
        assertEquals("fb_1", outcome.feedbackId)
        val error = outcome.error as CatchDevAttachmentsNotDelivered
        assertEquals(report.reportId, error.reportId)
        assertEquals(1, error.missingCount)
        assertEquals(403, (error.underlyingError as CatchDevError.Server).status)
        assertEquals("the entry is gone", 0, outbox.count())

        val warned = warnings()
        assertEquals("one line per missing attachment", 1, warned.size)
        assertTrue(warned.single().contains("gave up on screenshot attachment 0 of report ${report.reportId} after 5 attempts"))
        assertEquals("five attempts, five POSTs", 5, recorded().count { it.path == "/api/v1/feedback/report" })
    }

    /** A young report keeps retrying past 5 attempts: a burst of foregrounds can't use up a week. */
    @Test
    fun aYoungReportIsNotGivenUpEvenAfterManyAttempts() {
        route(put = { MockResponse().setResponseCode(403) })
        val outbox = outbox()
        val report = report() // sent just now
        assertTrue(outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))

        repeat(7) {
            assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId))
        }
        assertEquals(7, outbox.incompleteAttempts(report.reportId))
        assertArrayEqualsBytes(byteArrayOf(5, 5, 5), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
        assertTrue(warnings().isEmpty())
    }

    // MARK: - 4c. Backoff between attachment retries

    @Test
    fun theRetryBackoffDoublesFromAMinuteUpToSixHours() {
        assertEquals(60_000L, OutboxDelivery.retryDelayMs(1))
        assertEquals(120_000L, OutboxDelivery.retryDelayMs(2))
        assertEquals(240_000L, OutboxDelivery.retryDelayMs(3))
        assertEquals("4 h 16 min", 60_000L * 256, OutboxDelivery.retryDelayMs(9))
        assertEquals("60 s × 2^9 would pass 6 h", 6 * 3_600_000L, OutboxDelivery.retryDelayMs(10))
        assertEquals(6 * 3_600_000L, OutboxDelivery.retryDelayMs(1_000))
    }

    /**
     * After a counted attempt, flushes leave the entry alone until the backoff has passed —
     * measured from the attempts file's mtime, so a relaunch waits just the same — and then retry.
     */
    @Test
    fun aFlushLeavesAnEntryAloneUntilItsBackoffHasPassed() {
        route(put = { MockResponse().setResponseCode(403) })
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot())))
        val t0 = System.currentTimeMillis()
        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId) { t0 })
        val afterFirstAttempt = recorded().size

        fun flushAt(time: Long, box: FeedbackOutbox = outbox): List<OutboxDelivery.Outcome> {
            val outcomes = mutableListOf<OutboxDelivery.Outcome>()
            delivery(box) { time }.flush(config()) { outcomes += it }
            return outcomes
        }

        assertTrue("30 s after the attempt: still waiting", flushAt(t0 + 30_000).isEmpty())
        assertTrue("a relaunched outbox reads the same wait from disk", flushAt(t0 + 59_000, FeedbackOutbox(root)).isEmpty())
        assertEquals("waiting entries aren't even touched", 0, recorded().size)
        assertEquals(3, afterFirstAttempt)

        assertEquals("61 s: retried", listOf(OutboxDelivery.Outcome.AttachmentsPending("fb_1")), flushAt(t0 + 61_000))
        assertEquals(2, outbox.incompleteAttempts(report.reportId))
        assertTrue("the second wait is 2 min", flushAt(t0 + 61_000 + 119_000).isEmpty())
        assertEquals(listOf(OutboxDelivery.Outcome.AttachmentsPending("fb_1")), flushAt(t0 + 61_000 + 121_000))
    }

    /** A waiting entry is skipped, not a reason to stop: the reports behind it still go out. */
    @Test
    fun anEntryWaitingOutItsBackoffDoesNotBlockTheOthers() {
        route(put = { MockResponse().setResponseCode(403) }, report = { n -> ok("fb_$n") })
        val outbox = outbox()
        val waiting = report("waiting", time = secondsAgo(2))
        val fresh = report("fresh", time = secondsAgo(1))
        assertTrue(outbox.enqueue(waiting, listOf(screenshot())))
        assertTrue(outbox.enqueue(fresh, emptyList()))
        val t0 = System.currentTimeMillis()
        assertEquals(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, waiting.reportId) { t0 })
        recorded() // drain the first attempt's requests

        val outcomes = mutableListOf<OutboxDelivery.Outcome>()
        delivery(outbox) { t0 + 10_000 }.flush(config()) { outcomes += it }

        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_2")), outcomes)
        val requests = recorded()
        assertEquals("only the fresh report was sent", listOf("/api/v1/feedback/report"), requests.map { it.path })
        assertTrue(unescaped(requests.single().body.readUtf8()).contains("name=\"message\"\r\n\r\nfresh"))
        assertEquals(listOf(waiting.reportId), outbox.pending().map { it.reportId })
    }

    @Test
    fun theGiveUpRuleNeedsBothTheAttemptsAndTheAge() {
        val now = System.currentTimeMillis()
        val weekOld = Timestamps.format(now - 7 * DAY_MS)
        val sixDaysOld = Timestamps.format(now - 6 * DAY_MS)
        assertFalse("4 attempts, however old", OutboxDelivery.shouldGiveUp(4, Timestamps.format(now - 90 * DAY_MS), now))
        assertFalse("5 attempts, but only 6 days old", OutboxDelivery.shouldGiveUp(5, sixDaysOld, now))
        assertTrue("5 attempts and exactly 7 days", OutboxDelivery.shouldGiveUp(5, weekOld, now))
        assertTrue("a time that doesn't parse can't prove the report is young", OutboxDelivery.shouldGiveUp(5, "yesterday", now))
    }

    /**
     * The flush stops when the backend is unreachable, but NOT at an entry whose attachments are
     * pending — the backend answered, and one stuck upload must not strand every newer report.
     */
    @Test
    fun theFlushMovesPastAnEntryWhoseAttachmentsArePending() {
        route(put = { MockResponse().setResponseCode(403) }, report = { n -> ok("fb_$n", stored = 0) })
        val outbox = outbox()
        val stuck = report("stuck", time = secondsAgo(2))
        val plain = report("plain", time = secondsAgo(1))
        assertTrue(outbox.enqueue(stuck, listOf(screenshot())))
        assertTrue(outbox.enqueue(plain, emptyList()))

        val outcomes = mutableListOf<OutboxDelivery.Outcome>()
        delivery(outbox).flush(config()) { outcomes += it }

        assertEquals(
            listOf(OutboxDelivery.Outcome.AttachmentsPending("fb_1"), OutboxDelivery.Outcome.Delivered("fb_2")),
            outcomes,
        )
        assertEquals("only the stuck entry is left", listOf(stuck.reportId), outbox.pending().map { it.reportId })
    }

    /** A bad API key is a verdict on the REPORT — the mint's 401 doesn't delete anything; the POST's does. */
    @Test
    fun badApiKeyDeletesTheEntryOnTheReportPostNotOnTheAttachmentHop() {
        server.enqueue(MockResponse().setResponseCode(401)) // mint: refused → the blob stays pending...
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
        // Too Many Requests — our own burst. One answer per request the delivery makes: the
        // upload URL for the screenshot, then the report itself. With only the first, the
        // report POST found nothing queued on the mock server and this test passed by waiting
        // out two read timeouts (40 s) without the report ever being answered 429.
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setResponseCode(429))

        val outbox = outbox()
        val report = report()
        assertTrue("the entry must be persisted", outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5)))))

        assertEquals(OutboxDelivery.Outcome.Queued, deliver(outbox, report.reportId))
        assertEquals("a 429 is retryable, not a rejection", 1, outbox.count())
        assertArrayEqualsBytes(byteArrayOf(5, 5, 5), File(entryDir(report.reportId), "blobs/0.bin").readBytes())
        assertEquals("both requests were answered, neither timed out", 2, server.requestCount)
        server.takeRequest() // the upload-url request
        assertEquals("/api/v1/feedback/report", server.takeRequest().path)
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
        assertEquals("time offline never uses up the attempt limit", 0, outbox.incompleteAttempts(report.reportId))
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

    /** The caps evicting an entry is never silent — the user's report (or its attachments) is lost. */
    @Test
    fun anEvictionIsLoggedEvenWithDebugLoggingOff() {
        val outbox = outbox(maxEntries = 1)
        val oldest = report("1", time = "2026-01-01T00:00:01.000Z")
        outbox.enqueue(oldest, listOf(screenshot()))
        outbox.enqueue(report("2", time = "2026-01-01T00:00:02.000Z"), emptyList())

        assertFalse(entryDir(oldest.reportId).exists())
        assertEquals(
            listOf("outbox full: dropped report ${oldest.reportId} before it could be delivered"),
            warnings(),
        )
    }

    /** An evicted report that never reached the backend is reported as lost, text and all. */
    @Test
    fun anEvictedReportThatNeverReachedTheBackendIsReportedWhollyLost() {
        val evicted = mutableListOf<FeedbackOutbox.EvictedReport>()
        val outbox = outbox(maxEntries = 1) { evicted += it }
        val oldest = report("1", time = "2026-01-01T00:00:01.000Z")
        assertTrue(outbox.enqueue(oldest, listOf(screenshot())))
        assertTrue(outbox.enqueue(report("2", time = "2026-01-01T00:00:02.000Z"), emptyList()))

        assertEquals(
            listOf(FeedbackOutbox.EvictedReport(oldest.reportId, feedbackId = null, attempts = 0, missingAttachments = 1)),
            evicted,
        )
    }

    /** One whose text was acked carries the backend's id and how many attachments never landed. */
    @Test
    fun anEvictedReportWhoseTextLandedIsReportedWithItsBackendId() {
        val evicted = mutableListOf<FeedbackOutbox.EvictedReport>()
        val outbox = outbox(maxEntries = 1) { evicted += it }
        val acked = report("1", time = "2026-01-01T00:00:01.000Z")
        assertTrue(outbox.enqueue(acked, listOf(screenshot())))
        outbox.recordIncompleteAttempt(acked.reportId, "fb_acked", at = System.currentTimeMillis())
        assertTrue(outbox.enqueue(report("2", time = "2026-01-01T00:00:02.000Z"), emptyList()))

        assertEquals(listOf(FeedbackOutbox.EvictedReport(acked.reportId, "fb_acked", 1, 1)), evicted)
        assertEquals(
            "the eviction log line stays",
            listOf("outbox full: gave up on the attachments of report ${acked.reportId} (the report itself was delivered)"),
            warnings(),
        )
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

    /**
     * An SDK before 0.2.1 let an empty file be attached, and the backend refuses an upload of
     * 0 bytes, so such an entry used to ask for one on every attempt until the SDK gave up, a
     * week later. Now the empty attachment is left out before anything is asked for, with one
     * warning, and the report completes without it.
     */
    @Test
    fun anEmptyAttachmentQueuedByAnOlderSdkIsLeftOutAndTheReportCompletes() {
        val asked = CopyOnWriteArrayList<Long>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/v1/feedback/upload-url" -> {
                        asked += JSONObject(request.body.readUtf8()).getLong("size")
                        MockResponse().setResponseCode(400).setBody("{\"message\":\"size must be a positive whole number of bytes\"}")
                    }
                    "/api/v1/feedback/report" -> ok("fb_text_only")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        val empty = File(root.parentFile, "empty-from-0.2.0.txt").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(0))
        }
        val outbox = outbox()
        val report = report()
        // What 0.2.0 queued for a report with an empty file attached.
        assertTrue(outbox.enqueue(report, listOf(PendingBlob(AttachmentKind.FILE, "text/plain", "empty.txt", annotated = false, file = empty))))

        assertEquals(OutboxDelivery.Outcome.Delivered("fb_text_only"), deliver(outbox, report.reportId))
        assertEquals("an empty attachment is never asked for", emptyList<Long>(), asked.toList())
        assertEquals(0, outbox.count())
        assertEquals("said once", 1, warnings().count { it.contains("an empty file attachment was left out") })
        assertFalse("the report lists no attachment", unescaped(server.takeRequest().body.readUtf8()).contains("name=\"attachments\""))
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
     * "already uploaded" when the outbox can PROVE it with a receipt. Without one it is a failed
     * blob like any other: the report text goes out, but the entry stays until the bytes land.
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

        server.enqueue(ok("fb_1"))
        assertEquals("unreadable ≠ uploaded", OutboxDelivery.Outcome.AttachmentsPending("fb_1"), deliver(outbox, report.reportId))
        assertEquals("only the report POST went out", "/api/v1/feedback/report", server.takeRequest().path)
        assertEquals("and the entry is NOT deleted on its ack", 1, outbox.count())
        assertTrue("the bytes are still there, waiting for a retry", bytes.exists())
        assertNull("and nothing was recorded as uploaded", outbox.uploadedAttachment(report.reportId, 0))

        // The condition passes (memory freed up, storage unlocked) → the retry delivers it whole.
        bytes.setReadable(true)
        server.enqueue(mint("abc"))
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(ok("fb_1", stored = 1))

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

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }

    private fun assertArrayEqualsBytes(expected: ByteArray, actual: ByteArray) {
        assertTrue(
            "expected ${expected.toList()} but was ${actual.toList()}",
            expected.contentEquals(actual),
        )
    }
}
