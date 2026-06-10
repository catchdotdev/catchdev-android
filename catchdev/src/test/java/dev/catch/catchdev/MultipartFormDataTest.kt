package dev.catch.catchdev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultipartFormDataTest {
    @Test
    fun fieldEncoding() {
        val form = MultipartFormData("B")
        form.addField("message", "hello")
        val body = String(form.encoded(), Charsets.UTF_8)
        assertEquals(
            "--B\r\nContent-Disposition: form-data; name=\"message\"\r\n\r\nhello\r\n--B--\r\n",
            body,
        )
    }

    @Test
    fun fileEncoding() {
        val form = MultipartFormData("B")
        form.addFile("screenshot", "s.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
        val body = String(form.encoded(), Charsets.UTF_8)
        assertTrue(body.contains("name=\"screenshot\"; filename=\"s.jpg\""))
        assertTrue(body.contains("Content-Type: image/jpeg"))
        assertTrue(body.endsWith("--B--\r\n"))
    }

    @Test
    fun contentTypeHeader() {
        assertEquals("multipart/form-data; boundary=XYZ", MultipartFormData("XYZ").contentType)
    }
}
