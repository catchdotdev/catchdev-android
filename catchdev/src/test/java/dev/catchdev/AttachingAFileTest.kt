package dev.catchdev

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The reporter's Attach tool, from the tap to what the backend receives: the system picker is
 * asked for a document, its name and type come from the provider that holds it, it shows as a
 * card, and Send uploads it as a `file` attachment of the report.
 *
 * The picker itself is another app's screen, so the test answers for it: a document provider of
 * its own, and the result the picker would hand back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AttachingAFileTest {
    private lateinit var server: MockWebServer
    private lateinit var context: Context
    private lateinit var reporter: ActivityController<ReporterActivity>
    private lateinit var activity: ReporterActivity

    /** What the document provider says about each document: name, declared size, type. */
    private val documents = mutableMapOf<Uri, Triple<String, Long?, String>>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/v1/feedback/upload-url" ->
                        MockResponse().setBody("{\"uploadUrl\":\"http://127.0.0.1:${server.port}/upload/doc\",\"key\":\"feedback/uploads/doc.txt\"}")
                    "/upload/doc" -> MockResponse()
                    "/api/v1/feedback/report" -> MockResponse().setBody("{\"id\":\"fb_with_file\",\"attachments\":1}")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        server.start()
        context = ApplicationProvider.getApplicationContext()
        ShadowContentResolver.registerProviderInternal(AUTHORITY, Documents())
        CatchDev.stopForTesting()
        CatchDev.start(context, "ck_test_key", "http://127.0.0.1:${server.port}")
        CatchDev.awaitOutboxIdleForTesting()
        reporter = Robolectric.buildActivity(ReporterActivity::class.java).setup()
        activity = reporter.get()
    }

    @After
    fun tearDown() {
        runCatching { reporter.pause().stop().destroy() }
        CatchDev.reset()
        CatchDev.stopForTesting()
        runCatching { server.shutdown() }
    }

    @Test
    fun aPickedFileShowsAsACardAndIsUploadedWithTheReport() {
        val bytes = "02-11 12:00:01 E/Checkout: payment sheet failed to open\n".repeat(200).toByteArray()
        val log = document("crash-log.txt", "text/plain", bytes)

        pick(log)

        val card = awaitTagged<ViewGroup>("catchdev.reporter.attachment.0")
        assertEquals("the provider's name for it", "crash-log.txt", (card.getChildAt(0) as TextView).text.toString())

        tagged<EditText>("catchdev.reporter.message").setText("The log is attached")
        tagged<View>("catchdev.reporter.send").performClick()
        awaitTagged<View>("catchdev.reporter.success.done")

        val mint = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/feedback/upload-url", mint.path)
        val asked = JSONObject(mint.body.readUtf8())
        assertEquals("file", asked.getString("kind"))
        assertEquals("text/plain", asked.getString("contentType"))
        assertEquals("crash-log.txt", asked.getString("filename"))
        assertEquals(bytes.size.toLong(), asked.getLong("size"))

        val upload = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PUT", upload.method)
        assertEquals("text/plain", upload.getHeader("Content-Type"))
        assertArrayEquals("the file's own bytes, whole", bytes, upload.body.readByteArray())

        val report = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
        val listed = JSONArray(report.substringAfter("name=\"attachments\"\r\n\r\n").substringBefore("\r\n")).getJSONObject(0)
        assertEquals("feedback/uploads/doc.txt", listed.getString("key"))
        assertEquals("file", listed.getString("kind"))
        assertEquals("crash-log.txt", listed.getString("filename"))
    }

    /**
     * A file kept in the cloud arrives slowly. Until it has, Send says so and sends nothing:
     * a report sent now would go without the file the user just chose, and they could not tell.
     */
    @Test
    fun sendWaitsForAFileThatIsStillBeingRead() {
        val arrived = CountDownLatch(1)
        val bytes = "slow".toByteArray()
        val slow = document("from-the-cloud.txt", "text/plain", object : InputStream() {
            private val source = ByteArrayInputStream(bytes)
            override fun read(): Int {
                arrived.await(20, TimeUnit.SECONDS)
                return source.read()
            }
        })
        try {
            pick(slow)
            awaitTagged<View>("catchdev.reporter.attachment.loading.0")

            tagged<EditText>("catchdev.reporter.message").setText("Sent too soon")
            tagged<View>("catchdev.reporter.send").performClick()
            idle()

            assertEquals("Still adding your file — one moment.", ShadowToast.getTextOfLatestToast())
            assertNull("the sending screen is not up", activity.window.decorView.findViewWithTag<View>("catchdev.reporter.sending"))
            assertEquals("nothing was sent", 0, server.requestCount)
        } finally {
            arrived.countDown()
        }

        // Once it has arrived the card replaces the placeholder, and Send goes through with it.
        awaitTagged<View>("catchdev.reporter.attachment.0")
        tagged<View>("catchdev.reporter.send").performClick()
        awaitTagged<View>("catchdev.reporter.success.done")
        assertEquals("file", JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).getString("kind"))
    }

    @Test
    fun aFileOverTwentyFiveMegabytesIsRefusedWithoutBeingRead() {
        var opened = false
        val content = object : InputStream() {
            override fun read(): Int {
                opened = true
                return -1
            }
        }
        val huge = document("holiday.mov", "video/quicktime", content, declaredSize = 25L * 1024 * 1024 + 1)

        pick(huge)

        awaitToast("That file is too large (max 25 MB).")
        assertFalse("its size was enough to refuse it", opened)
        assertNull(activity.window.decorView.findViewWithTag<View>("catchdev.reporter.attachment.0"))
        assertTrue("the tool works again", tagged<View>("catchdev.reporter.tool.attach").isEnabled)
    }

    /**
     * A file with nothing in it can't be attached. The backend refuses an upload of 0 bytes, and
     * the queue would keep asking for a week before giving up. The reporter refuses it on the
     * spot, says so, and keeps nothing of it. This provider doesn't say how big the file is
     * (cloud providers often don't), so the bytes that arrive decide.
     */
    @Test
    fun anEmptyFileIsRefusedAndNothingIsUploadedForIt() {
        pick(document("empty.txt", "text/plain", ByteArrayInputStream(ByteArray(0))))

        awaitToast("That file is empty.")
        assertNull(activity.window.decorView.findViewWithTag<View>("catchdev.reporter.attachment.0"))
        assertTrue("the tool works again", tagged<View>("catchdev.reporter.tool.attach").isEnabled)
        assertEquals("nothing of it is kept", emptyList<File>(), AttachmentStaging.root(context).walk().filter { it.isFile }.toList())

        tagged<EditText>("catchdev.reporter.message").setText("Nothing attached")
        tagged<View>("catchdev.reporter.send").performClick()
        awaitTagged<View>("catchdev.reporter.success.done")
        val report = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("no upload URL was asked for", "/api/v1/feedback/report", report.path)
        assertFalse(report.body.readUtf8().contains("name=\"attachments\""))
        assertEquals(1, server.requestCount)
    }

    /** The backend keeps ten attachments. At ten, the tools that would add an eleventh say so. */
    @Test
    fun atTenAttachmentsTheAttachToolIsTurnedOff() {
        val limit = tagged<View>("catchdev.reporter.attachments.limit")
        for (n in 0 until 10) {
            assertTrue("room for one more after $n", tagged<View>("catchdev.reporter.tool.attach").isEnabled)
            assertFalse(limit.visibility == View.VISIBLE)
            pick(document("file-$n.txt", "text/plain", "file $n".toByteArray()))
            awaitTagged<View>("catchdev.reporter.attachment.$n")
        }

        assertFalse(tagged<View>("catchdev.reporter.tool.attach").isEnabled)
        assertFalse(tagged<View>("catchdev.reporter.tool.record").isEnabled)
        assertEquals(View.VISIBLE, limit.visibility)
        assertEquals("Up to 10 attachments", (limit as TextView).text.toString())

        // Taking one off makes room again.
        tagged<View>("catchdev.reporter.attachment.remove.0").performClick()
        assertTrue(tagged<View>("catchdev.reporter.tool.attach").isEnabled)
        assertFalse(limit.visibility == View.VISIBLE)
    }

    // MARK: - Helpers

    /** A document the provider holds, with what it will say about it. */
    private fun document(name: String, type: String, bytes: ByteArray, declaredSize: Long? = bytes.size.toLong()): Uri =
        document(name, type, ByteArrayInputStream(bytes), declaredSize)

    private fun document(name: String, type: String, content: InputStream, declaredSize: Long? = null): Uri {
        val uri = Uri.parse("content://$AUTHORITY/document/${documents.size}")
        documents[uri] = Triple(name, declaredSize, type)
        shadowOf(context.contentResolver).registerInputStream(uri, content)
        return uri
    }

    /** Tap Attach, and answer as the system picker would once the user chose [uri]. */
    private fun pick(uri: Uri) {
        tagged<View>("catchdev.reporter.tool.attach").performClick()
        val asked = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, asked.intent.action)
        shadowOf(activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(uri))
    }

    private fun <T : View> tagged(tag: String): T =
        activity.window.decorView.findViewWithTag(tag) ?: throw AssertionError("no view tagged $tag")

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The file is read on a thread of its own and lands on the main looper, which a test has to turn. */
    private fun <T : View> awaitTagged(tag: String): T {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            val view = activity.window.decorView.findViewWithTag<T>(tag)
            if (view != null && view.visibility == View.VISIBLE) return view
            Thread.sleep(25)
        }
        throw AssertionError("$tag never showed")
    }

    private fun awaitToast(text: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && ShadowToast.getTextOfLatestToast() != text) {
            idle()
            Thread.sleep(25)
        }
        assertEquals(text, ShadowToast.getTextOfLatestToast())
    }

    /** Answers what a document provider is asked about a picked document: its name, size and type. */
    private inner class Documents : ContentProvider() {
        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor {
            val (name, size, _) = documents.getValue(uri)
            return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf(name, size)) }
        }

        override fun getType(uri: Uri): String = documents.getValue(uri).third

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0
    }

    private companion object {
        const val AUTHORITY = "documents.example"
    }
}
