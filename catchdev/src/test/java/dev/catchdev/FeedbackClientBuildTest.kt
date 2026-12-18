package dev.catchdev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackClientBuildTest {
    @Test
    fun buildBodyEncodesFieldsAndFile() {
        val client = FeedbackClient(boundaryProvider = { "B" })
        val report = FeedbackReport("Login is broken").apply {
            email = "a@b.com"
            platform = "android"
            imageData = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        }
        val body = String(client.buildBody(report).encoded(), Charsets.UTF_8)
        assertTrue(body.contains("name=\"message\"\r\n\r\nLogin is broken"))
        assertTrue(body.contains("name=\"email\"\r\n\r\na@b.com"))
        assertTrue(body.contains("name=\"platform\"\r\n\r\nandroid"))
        assertTrue(body.contains("name=\"sdk\"\r\n\r\ncatchdev-android"))
        assertTrue(body.contains("name=\"reportId\"\r\n\r\n${report.reportId}"))
        assertTrue(body.contains("name=\"screenshot\"; filename=\"screenshot.jpg\""))
    }

    @Test
    fun theTraceIsAFieldOfItsOwnWhenTheReportHasOne() {
        val client = FeedbackClient(boundaryProvider = { "B" })
        val traced = FeedbackReport("Login is broken").apply { traceId = "4bf92f3577b34da6a3ce929d0e0e4736" }
        val body = String(client.buildBody(traced).encoded(), Charsets.UTF_8)
        assertTrue(body.contains("name=\"traceId\"\r\n\r\n4bf92f3577b34da6a3ce929d0e0e4736\r\n"))

        // A report queued by an SDK before 0.2.8 has none.
        val untraced = String(client.buildBody(FeedbackReport("Login is broken")).encoded(), Charsets.UTF_8)
        assertFalse(untraced.contains("name=\"traceId\""))
    }

    @Test
    fun reportIdIsStablePerReportAndUniqueAcrossReports() {
        val a = FeedbackReport("a")
        val b = FeedbackReport("b")
        assertTrue(a.reportId.isNotEmpty())
        assertNotEquals(a.reportId, b.reportId)

        // The same report encodes the same reportId every time — the retry replays it.
        val client = FeedbackClient(boundaryProvider = { "B" })
        val first = String(client.buildBody(a).encoded(), Charsets.UTF_8)
        val second = String(client.buildBody(a).encoded(), Charsets.UTF_8)
        assertEquals(first, second)
    }
}
