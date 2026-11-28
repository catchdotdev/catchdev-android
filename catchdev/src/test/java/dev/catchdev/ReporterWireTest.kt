package dev.catchdev

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/**
 * Wire-contract coverage for the redesigned reporter's new fields: multipart encoding,
 * report-model serialization, and the two-hop attachment upload handshake. Robolectric is
 * required for `org.json` (used by attachment/meta serialization) and works with a real
 * loopback `MockWebServer`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReporterWireTest {
    @Test
    fun buildBodyEncodesTypeSeverityAreaAttachmentsAndDiagnostics() {
        val client = FeedbackClient(boundaryProvider = { "B" })
        val report =
            FeedbackReport("Crash on launch").apply {
                type = ReportType.BUG
                severity = Severity.BLOCKS
                area = "Payments"
                attachments =
                    listOf(
                        Attachment("feedback/uploads/a.png", AttachmentKind.SCREENSHOT, "image/png", 12, "a.png", true),
                    )
                sessionId = "ses_1"
                failedRequests = listOf(FailedRequest("POST", "https://h/c", 500))
            }
        val body = String(client.buildBody(report).encoded(), Charsets.UTF_8)
        assertTrue(body.contains("name=\"type\"\r\n\r\nbug"))
        assertTrue(body.contains("name=\"severity\"\r\n\r\nblocks"))
        assertTrue(body.contains("name=\"area\"\r\n\r\nPayments"))
        assertTrue(body.contains("name=\"attachments\""))
        assertTrue(body.contains("\"kind\":\"screenshot\""))
        assertTrue(body.contains("catchdev.sessionId"))
        assertTrue(body.contains("catchdev.failedRequests"))
        assertTrue(body.contains("\"status\":500"))
    }

    @Test
    fun defaultTypeIsFeedbackAndOptionalsAreOmitted() {
        val client = FeedbackClient(boundaryProvider = { "B" })
        val body = String(client.buildBody(FeedbackReport("x")).encoded(), Charsets.UTF_8)
        assertTrue(body.contains("name=\"type\"\r\n\r\nfeedback"))
        assertFalse(body.contains("name=\"severity\""))
        assertFalse(body.contains("name=\"attachments\""))
    }

    @Test
    fun encodesLocaleAndTimezone() {
        val client = FeedbackClient(boundaryProvider = { "B" })
        val report = FeedbackReport("x").apply {
            locale = "en-US"
            timezone = "America/New_York"
        }
        val body = String(client.buildBody(report).encoded(), Charsets.UTF_8)
        assertTrue(body.contains("name=\"locale\"\r\n\r\nen-US"))
        assertTrue(body.contains("name=\"timezone\"\r\n\r\nAmerica/New_York"))
    }

    @Test
    fun attachmentsJsonEncodesEntries() {
        val report =
            FeedbackReport("x").apply {
                attachments =
                    listOf(Attachment("feedback/uploads/a.png", AttachmentKind.SCREENSHOT, "image/png", 5, "a.png", true))
            }
        val json = report.attachmentsJson()!!
        assertTrue(json.contains("\"kind\":\"screenshot\""))
        assertTrue(json.contains("\"annotated\":true"))
        assertTrue(json.contains("a.png"))
    }

    @Test
    fun uploaderMintsUrlThenPutsAndReturnsAttachment() {
        val server = MockWebServer()
        server.start()
        val putUrl = server.url("/put/abc").toString()
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("{\"uploadUrl\":\"$putUrl\",\"key\":\"feedback/uploads/abc.png\"}"),
        )
        server.enqueue(MockResponse().setResponseCode(200))
        val config = Configuration("k", server.url("/").toString().trimEnd('/'))

        val attachment =
            AttachmentUploader().upload(
                byteArrayOf(1, 2, 3, 4), AttachmentKind.SCREENSHOT, "image/png", "a.png", true, config,
            )
        assertEquals("feedback/uploads/abc.png", attachment.key)
        assertEquals(4, attachment.size)
        assertTrue(attachment.annotated)
        assertEquals("/api/v1/feedback/upload-url", server.takeRequest().path)
        assertEquals("PUT", server.takeRequest().method)
        server.shutdown()
    }

    /** A file is uploaded from disk as a stream: same handshake, same bytes, never loaded whole. */
    @Test
    fun uploaderStreamsAFileFromDisk() {
        val server = MockWebServer()
        server.start()
        val putUrl = server.url("/put/abc").toString()
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("{\"uploadUrl\":\"$putUrl\",\"key\":\"feedback/uploads/abc.zip\"}"),
        )
        server.enqueue(MockResponse().setResponseCode(200))
        val config = Configuration("k", server.url("/").toString().trimEnd('/'))
        val bytes = ByteArray(150_000) { (it % 251).toByte() }
        val file = File.createTempFile("catchdev-upload", ".zip").apply { writeBytes(bytes) }

        val attachment = AttachmentUploader().upload(file, AttachmentKind.FILE, "application/zip", "logs.zip", false, config)

        assertEquals("feedback/uploads/abc.zip", attachment.key)
        assertEquals(bytes.size, attachment.size)
        val mint = server.takeRequest()
        assertEquals("k", mint.getHeader("x-access-token"))
        assertTrue(mint.body.readUtf8().contains("\"size\":${bytes.size}"))
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("application/zip", put.getHeader("Content-Type"))
        assertEquals("the upload host never sees the access key", null, put.getHeader("x-access-token"))
        assertTrue(bytes.contentEquals(put.body.readByteArray()))
        file.delete()
        server.shutdown()
    }

    /** The file is opened before an upload URL is asked for, so one that is gone mints nothing. */
    @Test
    fun uploaderAsksForNoUploadUrlForAFileThatIsGone() {
        val server = MockWebServer()
        server.start()
        val config = Configuration("k", server.url("/").toString().trimEnd('/'))
        val gone = File(System.getProperty("java.io.tmpdir"), "catchdev-gone-${System.nanoTime()}.txt")

        try {
            AttachmentUploader().upload(gone, AttachmentKind.FILE, "text/plain", "gone.txt", false, config)
            fail("a file that isn't there can't be uploaded")
        } catch (e: IOException) {
            assertEquals(0, server.requestCount)
        }
        server.shutdown()
    }

    @Test
    fun uploaderSurfacesMintError() {
        val server = MockWebServer()
        server.start()
        server.enqueue(MockResponse().setResponseCode(401))
        val config = Configuration("k", server.url("/").toString().trimEnd('/'))
        try {
            AttachmentUploader().upload(byteArrayOf(1), AttachmentKind.FILE, "application/pdf", "x.pdf", false, config)
            fail("expected a server error")
        } catch (e: CatchDevError.Server) {
            assertEquals(401, e.status)
        }
        server.shutdown()
    }
}
