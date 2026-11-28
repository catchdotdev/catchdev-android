package dev.catchdev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedbackReportTest {
    @Test
    fun defaults() {
        val report = FeedbackReport("hi")
        assertEquals("catchdev-android", report.sdk)
        assertEquals(SdkInfo.VERSION, report.sdkVersion)
        assertTrue(report.time.isNotEmpty())
    }

    @Test
    fun metadataJsonNullWhenEmpty() {
        assertNull(FeedbackReport("hi").metadataJson())
    }

    @Test
    fun metadataJsonSortedAndStable() {
        val report = FeedbackReport("hi").apply { metadata = mapOf("b" to "2", "a" to "1") }
        assertEquals("{\"a\":\"1\",\"b\":\"2\"}", report.metadataJson())
    }

    /**
     * The backend answers a message over 5,000 characters with a 400, which is permanent: the
     * report would be deleted. Whoever builds a report, it carries no more than that.
     */
    @Test
    fun aMessageIsCutToWhatTheBackendTakes() {
        assertEquals("x".repeat(5_000), FeedbackReport("x".repeat(6_000)).message)
        assertEquals("y".repeat(5_000), FeedbackReport("y".repeat(5_000)).message)
        assertEquals("what is sent", "x".repeat(5_000), sentMessage(FeedbackReport("x".repeat(6_000))))
        // An emoji across the limit goes whole: half of one is not a character, and is sent as "?".
        assertEquals("z".repeat(4_999), FeedbackReport("z".repeat(4_999) + "😀" + "more").message)
    }

    /** One queued before the cap is cut as it is read back, so it is delivered rather than refused. */
    @Test
    fun aQueuedReportIsCutAsItIsReadBack() {
        val stored = FeedbackReport("short").toJson().put("message", "q".repeat(7_000))
        assertEquals("q".repeat(5_000), FeedbackReport.fromJson(stored)!!.message)
    }

    private fun sentMessage(report: FeedbackReport): String {
        val body = String(FeedbackClient(boundaryProvider = { "B" }).buildBody(report).encoded(), Charsets.UTF_8)
        return body.substringAfter("name=\"message\"\r\n\r\n").substringBefore("\r\n--B")
    }
}
