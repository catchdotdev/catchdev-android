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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.security.MessageDigest

/**
 * A queued report belongs to the key and endpoint it was queued under, and to nobody else.
 *
 * The host can call `CatchDev.start` again with another key (the user switched account, or
 * signed out and someone else signed in) or another endpoint (another environment). Before each
 * entry recorded its destination, the next flush sent everything in the queue with whatever key
 * was current: one tenant's reports, screenshots included, in another tenant's dashboard.
 *
 * Also here: entries don't wait forever (30 days), a redirect is never followed on any hop,
 * queued files are uploaded from disk, and an upload URL never reaches a log line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OutboxDestinationTest {
    private lateinit var server: MockWebServer

    /** A second backend: another environment's endpoint, or where a redirect points. */
    private lateinit var other: MockWebServer
    private lateinit var root: File
    private val dropped = mutableListOf<FeedbackOutbox.EvictedReport>()

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        other = MockWebServer().apply { start() }
        root = FeedbackOutbox.defaultDirectory(ApplicationProvider.getApplicationContext<Context>())
        root.deleteRecursively()
        dropped.clear()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching { other.shutdown() }
        root.deleteRecursively()
    }

    // MARK: - Helpers

    private fun endpoint(of: MockWebServer = server) = "http://127.0.0.1:${of.port}"

    private val accountA get() = Configuration("ck_account_a", endpoint())
    private val accountB get() = Configuration("ck_account_b", endpoint())

    /** Account A's key, but another backend. */
    private val otherBackend get() = Configuration("ck_account_a", endpoint(other))

    private fun outbox() = FeedbackOutbox(root, onEvicted = { dropped += it })

    private fun delivery(outbox: FeedbackOutbox, now: Long = System.currentTimeMillis()) =
        OutboxDelivery(outbox, FeedbackClient(boundaryProvider = { "B" }), AttachmentUploader()) { now }

    private fun flush(outbox: FeedbackOutbox, configuration: Configuration, now: Long = System.currentTimeMillis()): List<OutboxDelivery.Outcome> {
        val outcomes = mutableListOf<OutboxDelivery.Outcome>()
        delivery(outbox, now).flush(configuration) { outcomes += it }
        return outcomes
    }

    private fun report(message: String = "written under account A", ageDays: Int = 0, now: Long = System.currentTimeMillis()) =
        FeedbackReport(message).apply { time = Timestamps.format(now - ageDays * DAY_MS) }

    private fun screenshot(bytes: ByteArray = byteArrayOf(1, 2, 3, 4)) =
        PendingBlob(AttachmentKind.SCREENSHOT, "image/jpeg", "screenshot.jpg", annotated = false, data = bytes)

    private fun ok(id: String) = MockResponse().setResponseCode(200).setBody("{\"id\":\"$id\"}")

    private fun entryDir(reportId: String) = File(root, reportId)

    private fun warnings() = ShadowLog.getLogsForTag("CatchDev").filter { it.type == Log.WARN }.map { it.msg }

    // MARK: - 1. Another key

    @Test
    fun aReportQueuedUnderOneKeyIsNeverSentWithAnother() {
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, emptyList(), accountA.destination))

        // The app is now started with account B's key. Its flushes leave the entry alone.
        assertTrue(flush(outbox, accountB).isEmpty())
        assertEquals("nothing was sent with account B's key", 0, server.requestCount)
        assertEquals("and the report is still queued, for account A", 1, outbox.count())

        // Account A again: now it goes out, with account A's key.
        server.enqueue(ok("fb_a"))
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_a")), flush(outbox, accountA))
        assertEquals("ck_account_a", server.takeRequest().getHeader("x-access-token"))
        assertEquals(0, outbox.count())
    }

    // MARK: - 2. Another endpoint

    @Test
    fun aReportQueuedForOneEndpointIsNeverSentToAnother() {
        val outbox = outbox()
        assertTrue(outbox.enqueue(report(), listOf(screenshot()), accountA.destination))

        other.enqueue(ok("fb_wrong_backend"))
        assertTrue(flush(outbox, otherBackend).isEmpty())

        assertEquals("the other backend heard nothing", 0, other.requestCount)
        assertEquals(0, server.requestCount)
        assertEquals(1, outbox.count())
    }

    /** The interactive Send goes through the same check as a flush: there is one way to deliver. */
    @Test
    fun aDeliveryByIdIsHeldToTheSameRule() {
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, emptyList(), accountA.destination))

        outbox.hold(report.reportId)
        val outcome = delivery(outbox).deliverHeld(report.reportId, accountB)
        outbox.release(report.reportId)

        assertEquals(OutboxDelivery.Outcome.Queued, outcome)
        assertEquals(0, server.requestCount)
        assertEquals(1, outbox.count())
    }

    // MARK: - 3. What is written down

    /** Only a hash of the key is stored. The key itself is never written to the device. */
    @Test
    fun theAccessKeyItselfIsNeverWrittenToTheDevice() {
        val key = "ck_live_do_not_store_me"
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot()), Configuration(key, endpoint()).destination))

        val files = root.walkTopDown().filter { it.isFile }.toList()
        assertTrue("the entry is there to be searched", files.size >= 4)
        for (file in files) {
            assertFalse("${file.name} holds the access key", String(file.readBytes(), Charsets.ISO_8859_1).contains(key))
        }

        val stored = JSONObject(File(entryDir(report.reportId), "destination.json").readText())
        assertEquals(endpoint(), stored.getString("endpoint"))
        val sha256 = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(sha256, stored.getString("keyHash"))
    }

    @Test
    fun aDestinationIsTheEndpointAndTheKey() {
        val a = Configuration("ck_account_a", "https://api.example.com").destination
        assertEquals(a, Configuration("ck_account_a", "https://api.example.com").destination)
        assertEquals("a trailing slash is not another endpoint", a, Configuration("ck_account_a", "https://api.example.com/").destination)
        assertFalse(a == Configuration("ck_account_b", "https://api.example.com").destination)
        assertFalse(a == Configuration("ck_account_a", "https://staging.example.com").destination)
    }

    /**
     * The letter case of the scheme and host doesn't make another endpoint (the Apple SDK's rule):
     * an app that tidies `HTTPS://API.example.com` in its next release must not strand the reports
     * queued under the old spelling. The path keeps its case, since a server may tell them apart.
     */
    @Test
    fun theCaseOfTheSchemeAndHostIsNotAnotherEndpoint() {
        val a = Configuration("ck_account_a", "https://api.example.com").destination
        assertEquals(a, Configuration("ck_account_a", "HTTPS://API.Example.COM/").destination)
        assertFalse(
            Configuration("ck_account_a", "https://api.example.com/Feedback").destination ==
                Configuration("ck_account_a", "https://api.example.com/feedback").destination,
        )

        // Queued under one spelling, delivered under the other: even an entry whose
        // destination.json was written before endpoints were compared this way.
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, emptyList(), accountA.destination))
        File(entryDir(report.reportId), "destination.json").writeText(
            JSONObject().put("endpoint", "HTTP://LOCALHOST:${server.port}/").put("keyHash", accountA.destination.keyHash).toString(),
        )
        server.enqueue(ok("fb_tidied"))

        val tidied = Configuration("ck_account_a", "http://localhost:${server.port}")
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_tidied")), flush(outbox, tidied))
        assertEquals(0, outbox.count())
    }

    // MARK: - 4. Entries written before destinations existed

    /**
     * An entry from an SDK that recorded no destination is adopted by the first flush that finds
     * it — where it would have gone anyway — and from then on it is that destination's alone.
     */
    @Test
    fun anEntryWithNoDestinationIsAdoptedOnceAndBelongsThereFromThenOn() {
        val outbox = outbox()
        val report = report("queued before the upgrade")
        assertTrue(outbox.enqueue(report, emptyList(), accountA.destination))
        val stamp = File(entryDir(report.reportId), "destination.json")
        assertTrue(stamp.delete()) // as the older SDK left it

        // Account B is the configuration in force at the first flush after the upgrade.
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(listOf(OutboxDelivery.Outcome.Queued), flush(outbox, accountB))
        assertEquals("ck_account_b", server.takeRequest().getHeader("x-access-token"))
        assertEquals(accountB.destination, Destination.fromJson(JSONObject(stamp.readText())))

        // It did not land, and the app moves to account A. It is not A's to send.
        assertTrue(flush(outbox, accountA).isEmpty())
        assertEquals(1, server.requestCount)

        server.enqueue(ok("fb_b"))
        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_b")), flush(outbox, accountB))
    }

    /** A destination that can't be read is nobody's to send to: fail closed, and let it expire. */
    @Test
    fun anEntryWhoseDestinationCannotBeReadIsNotSent() {
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, emptyList(), accountA.destination))
        File(entryDir(report.reportId), "destination.json").writeText("{ not json")

        assertTrue(flush(outbox, accountA).isEmpty())
        assertEquals(0, server.requestCount)
        assertEquals(1, outbox.count())
    }

    @Test
    fun anEntryThatIsGoneBelongsToNobody() {
        assertFalse(outbox().claim("no-such-report", accountA.destination))
        assertFalse("and claiming it created nothing", entryDir("no-such-report").exists())
    }

    // MARK: - 5. Nothing waits forever

    /**
     * A report queued for an account that never signs in again would otherwise stay on the
     * device for good. After 30 days it is dropped — loudly, like every other loss.
     */
    @Test
    fun aReportNobodyCameBackForIsDroppedAfterThirtyDays() {
        val now = System.currentTimeMillis()
        val outbox = outbox()
        val old = report("31 days old", ageDays = 31, now = now)
        val young = report("29 days old", ageDays = 29, now = now)
        assertTrue(outbox.enqueue(old, listOf(screenshot()), accountA.destination))
        assertTrue(outbox.enqueue(young, emptyList(), accountA.destination))

        assertTrue(flush(outbox, accountB, now).isEmpty())

        assertEquals("neither was sent", 0, server.requestCount)
        assertEquals(listOf(young.reportId), outbox.pending().map { it.reportId })
        assertFalse(entryDir(old.reportId).exists())
        assertEquals(
            listOf(FeedbackOutbox.EvictedReport(old.reportId, feedbackId = null, attempts = 0, missingAttachments = 1, expired = true)),
            dropped,
        )
        assertEquals(listOf("queued for too long: dropped report ${old.reportId} before it could be delivered"), warnings())
    }

    /** The age limit is applied after the delivery pass, so being old is not a reason to be lost. */
    @Test
    fun anOldReportThatCanStillBeDeliveredIsDeliveredNotDropped() {
        val now = System.currentTimeMillis()
        val outbox = outbox()
        assertTrue(outbox.enqueue(report("a month offline", ageDays = 45, now = now), emptyList(), accountA.destination))
        server.enqueue(ok("fb_late"))

        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_late")), flush(outbox, accountA, now))
        assertTrue(dropped.isEmpty())
        assertTrue(warnings().isEmpty())
    }

    @Test
    fun anOldReportTheServerStillWillNotTakeIsDropped() {
        val now = System.currentTimeMillis()
        val outbox = outbox()
        val old = report(ageDays = 31, now = now)
        assertTrue(outbox.enqueue(old, emptyList(), accountA.destination))
        server.enqueue(MockResponse().setResponseCode(503))

        assertEquals("it got its chance first", listOf(OutboxDelivery.Outcome.Queued), flush(outbox, accountA, now))
        assertEquals(1, server.requestCount)
        assertEquals(0, outbox.count())
        assertEquals(listOf(old.reportId), dropped.map { it.reportId })
    }

    /** Deleting an entry under the worker delivering it is the one thing the outbox never does. */
    @Test
    fun aReportBeingDeliveredIsNotExpiredUnderItsWorker() {
        val now = System.currentTimeMillis()
        val outbox = outbox()
        val old = report(ageDays = 31, now = now)
        assertTrue(outbox.enqueue(old, emptyList(), accountA.destination))

        outbox.hold(old.reportId)
        outbox.expire(now)
        assertTrue(entryDir(old.reportId).exists())

        outbox.release(old.reportId)
        outbox.expire(now)
        assertFalse(entryDir(old.reportId).exists())
    }

    /** A time that doesn't parse says nothing about age, so the entry's own file does. */
    @Test
    fun aReportWhoseTimeCannotBeReadIsAgedByWhenItWasWritten() {
        val now = System.currentTimeMillis()
        val outbox = outbox()
        val recent = FeedbackReport("written just now").apply { time = "yesterday" }
        val stale = FeedbackReport("written long ago").apply { time = "last year" }
        assertTrue(outbox.enqueue(recent, emptyList(), accountA.destination))
        assertTrue(outbox.enqueue(stale, emptyList(), accountA.destination))
        assertTrue(File(entryDir(stale.reportId), "report.json").setLastModified(now - 31 * DAY_MS))

        outbox.expire(now)

        assertTrue(entryDir(recent.reportId).exists())
        assertFalse(entryDir(stale.reportId).exists())
    }

    /** What the host hears: the same shape as an eviction, with the reason named. */
    @Test
    fun anExpiredReportsOutcomeSaysWhatWasLost() {
        val now = System.currentTimeMillis()
        val outbox = outbox()
        val acked = report(ageDays = 31, now = now)
        assertTrue(outbox.enqueue(acked, listOf(screenshot()), accountA.destination))
        outbox.recordIncompleteAttempt(acked.reportId, "fb_acked", at = now - DAY_MS)

        outbox.expire(now)

        val lost = FeedbackOutbox.EvictedReport(acked.reportId, "fb_acked", attempts = 1, missingAttachments = 1, expired = true)
        assertEquals(listOf(lost), dropped)
        assertEquals(
            listOf("queued for too long: gave up on the attachments of report ${acked.reportId} (the report itself was delivered)"),
            warnings(),
        )

        // The text is in the dashboard, so the host gets its id and the attachments that are not.
        val partly = CatchDev.outcomeForEviction(lost)
        assertEquals("fb_acked", partly.feedbackId)
        val missing = partly.error as CatchDevAttachmentsNotDelivered
        assertEquals(1, missing.missingCount)
        assertEquals(acked.reportId, (missing.underlyingError as CatchDevReportExpired).reportId)

        // Never delivered at all: no id, and the expiry itself is the error.
        val wholly = CatchDev.outcomeForEviction(FeedbackOutbox.EvictedReport("r1", null, attempts = 0, missingAttachments = 0, expired = true))
        assertNull(wholly.feedbackId)
        assertEquals("r1", (wholly.error as CatchDevReportExpired).reportId)
    }

    // MARK: - 6. A redirect is never followed

    /**
     * Each hop answers with a redirect to another host. None is followed: the report stays
     * queued, the attachment stays on disk, and the other host hears nothing — not the access
     * key, not the report, not the screenshot.
     */
    @Test
    fun aRedirectOnAnyHopIsNeverFollowedAndNothingIsLost() {
        val elsewhere = other.url("/collect").toString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/v1/feedback/upload-url" ->
                        MockResponse().setResponseCode(200)
                            .setBody("{\"uploadUrl\":\"${endpoint()}/put/k1\",\"key\":\"feedback/uploads/k1\"}")
                    path.startsWith("/put/") -> MockResponse().setResponseCode(307).addHeader("Location", elsewhere)
                    else -> MockResponse().setResponseCode(302).addHeader("Location", elsewhere)
                }
            }
        }
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot(byteArrayOf(7, 7, 7))), accountA.destination))

        assertEquals("a redirect is \"not now\", not a verdict on the report", listOf(OutboxDelivery.Outcome.Queued), flush(outbox, accountA))

        assertEquals("the redirect target heard nothing", 0, other.requestCount)
        assertEquals("mint, PUT, report: each made once", 3, server.requestCount)
        assertEquals(1, outbox.count())
        assertTrue(byteArrayOf(7, 7, 7).contentEquals(File(entryDir(report.reportId), "blobs/0.bin").readBytes()))
        assertEquals("a redirected POST is no acknowledgement", 0, outbox.incompleteAttempts(report.reportId))
    }

    /** The mint itself redirected: the attachment waits, and the report still goes out. */
    @Test
    fun aRedirectedMintLeavesTheAttachmentPending() {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", other.url("/api/v1/feedback/upload-url")))
        server.enqueue(ok("fb_1"))
        val outbox = outbox()
        assertTrue(outbox.enqueue(report(), listOf(screenshot()), accountA.destination))

        assertEquals(listOf(OutboxDelivery.Outcome.AttachmentsPending("fb_1")), flush(outbox, accountA))
        assertEquals(0, other.requestCount)
    }

    // MARK: - 7. Upload URLs must be https too

    /**
     * The backend hands out the upload URL. One that is plain http to some other host is refused
     * like any failed upload: the attachment waits, the report's text still lands, and nothing
     * is sent in the clear.
     */
    @Test
    fun anUploadUrlThatIsNotHttpsIsRefused() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("{\"uploadUrl\":\"http://uploads.example.com/put/x?X-Amz-Signature=SECRETSIG\",\"key\":\"feedback/uploads/x\"}"),
        )
        server.enqueue(ok("fb_1"))
        val outbox = outbox()
        val report = report()
        assertTrue(outbox.enqueue(report, listOf(screenshot(byteArrayOf(5, 5, 5))), accountA.destination))

        assertEquals(listOf(OutboxDelivery.Outcome.AttachmentsPending("fb_1")), flush(outbox, accountA))
        assertEquals("mint and report; the upload never left", 2, server.requestCount)
        assertTrue(byteArrayOf(5, 5, 5).contentEquals(File(entryDir(report.reportId), "blobs/0.bin").readBytes()))
    }

    // MARK: - 8. Attachments are uploaded from disk

    /** A file the user attached is copied into the entry and streamed from there, byte for byte. */
    @Test
    fun aFileIsCopiedIntoTheEntryAndUploadedFromDisk() {
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        val picked = File(root.parentFile, "picked-by-the-user.bin").apply {
            parentFile!!.mkdirs()
            writeBytes(bytes)
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"uploadUrl\":\"${endpoint()}/put/k1\",\"key\":\"feedback/uploads/k1\"}"))
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\",\"attachments\":1}"))
        val outbox = outbox()
        val report = report()

        assertTrue(outbox.enqueue(report, listOf(PendingBlob(AttachmentKind.FILE, "application/zip", "logs.zip", annotated = false, file = picked)), accountA.destination))
        assertTrue("the reporter's copy is left alone: Send can be tapped again", picked.exists())
        assertTrue(bytes.contentEquals(File(entryDir(report.reportId), "blobs/0.bin").readBytes()))

        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_1")), flush(outbox, accountA))
        val mint = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(bytes.size, mint.getInt("size"))
        assertEquals("logs.zip", mint.getString("filename"))
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals(bytes.size.toString(), put.getHeader("Content-Length"))
        assertTrue(bytes.contentEquals(put.body.readByteArray()))
        picked.delete()
    }

    /**
     * A staged file can be gone by the time Send copies it: a `start()` in another of the app's
     * processes took a folder it didn't know was in use. That attachment is left out, with a
     * warning, and the rest of the report is queued and delivered. It used to fail the whole
     * entry, and the fallback send then asked for an upload URL for a file that wasn't there.
     */
    @Test
    fun aFileThatIsGoneBySendIsLeftOutAndTheRestIsDelivered() {
        val present = File(root.parentFile, "still-there.txt").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(5, 6, 7))
        }
        val gone = File(root.parentFile, "reaped-by-another-process.txt")
        val outbox = outbox()
        val report = report()

        val blobs = listOf(
            screenshot(),
            PendingBlob(AttachmentKind.FILE, "text/plain", "gone.txt", annotated = false, file = gone),
            PendingBlob(AttachmentKind.FILE, "text/plain", "there.txt", annotated = false, file = present),
        )
        assertTrue("the report is queued", outbox.enqueue(report, blobs, accountA.destination))
        assertEquals(2, outbox.entry(report.reportId)!!.blobs.size)
        assertTrue(warnings().any { it.contains(report.reportId) && it.contains("a file attachment could not be read") })

        for (key in listOf("k1", "k2")) {
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"uploadUrl\":\"${endpoint()}/put/$key\",\"key\":\"feedback/uploads/$key\"}"))
            server.enqueue(MockResponse().setResponseCode(200))
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\",\"attachments\":2}"))

        assertEquals(listOf(OutboxDelivery.Outcome.Delivered("fb_1")), flush(outbox, accountA))
        assertEquals("two uploads and the report: nothing asked for the missing file", 5, server.requestCount)
        val firstMint = server.takeRequest()
        server.takeRequest() // its PUT
        val secondMint = server.takeRequest()
        server.takeRequest() // its PUT
        assertEquals("screenshot", JSONObject(firstMint.body.readUtf8()).getString("kind"))
        assertEquals("there.txt", JSONObject(secondMint.body.readUtf8()).getString("filename"))
        // Android's org.json writes "/" as "\/".
        val sent = server.takeRequest().body.readUtf8().replace("\\/", "/")
        assertTrue(sent.contains("feedback/uploads/k1") && sent.contains("feedback/uploads/k2"))
        assertFalse(sent.contains("gone.txt"))
        present.delete()
    }

    // MARK: - 9. An upload URL is a credential

    /**
     * Giving up on an attachment is logged even with debug logging off, and the error goes to
     * the host's listener. Neither may carry the presigned URL: a JSON error quotes the text it
     * choked on, and here that text is the backend's answer with the URL in it.
     */
    @Test
    fun aPresignedUrlNeverReachesALogLineOrTheHostsError() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/api/v1/feedback/upload-url") {
                    // Cut off mid-answer, with the upload URL already in it.
                    MockResponse().setResponseCode(200)
                        .setBody("{\"uploadUrl\":\"https://uploads.example.com/x?X-Amz-Signature=SECRETSIG\",\"key\":")
                } else {
                    MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_1\",\"attachments\":0}")
                }
        }
        val now = System.currentTimeMillis()
        val outbox = outbox()
        val old = report(ageDays = 8, now = now)
        assertTrue(outbox.enqueue(old, listOf(screenshot()), accountA.destination))
        repeat(4) { outbox.recordIncompleteAttempt(old.reportId, "fb_1", at = now - DAY_MS) }

        val outcome = flush(outbox, accountA, now).single() as OutboxDelivery.Outcome.Rejected

        val gaveUp = warnings().single()
        assertEquals(
            "gave up on screenshot attachment 0 of report ${old.reportId} after 5 attempts: the upload-url answer was not JSON",
            gaveUp,
        )
        val error = outcome.error as CatchDevAttachmentsNotDelivered
        val said = generateSequence<Throwable>(error) { it.cause }.mapNotNull { it.message } +
            sequenceOf((error.underlyingError as CatchDevError.Transport).error.message.orEmpty())
        assertFalse("the signature reached the host's error: ${said.toList()}", said.any { it.contains("SECRETSIG") })
        assertFalse(ShadowLog.getLogsForTag("CatchDev").any { it.msg.contains("SECRETSIG") })
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
