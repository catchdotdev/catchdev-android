package dev.catch.catchdev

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
        assertTrue(body.contains("name=\"screenshot\"; filename=\"screenshot.jpg\""))
    }
}
