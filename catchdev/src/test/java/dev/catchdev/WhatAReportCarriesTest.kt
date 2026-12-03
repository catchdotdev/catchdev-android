package dev.catchdev

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What the host app tells the SDK, and what the SDK collects for it, as it arrives in a report:
 * the user, the contact address, metadata, the environment, the breadcrumb trail and the failed
 * requests. Each goes through `CatchDev` the way an app sets it and is read off the request the
 * backend would receive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WhatAReportCarriesTest {
    @get:Rule
    val phone = Phone()

    class MainActivity : HostActivity()

    private lateinit var server: MockWebServer
    private lateinit var context: Context

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        context = ApplicationProvider.getApplicationContext()
        CatchDev.stopForTesting() // start from an app that has not called start()
        CatchDev.start(context, "ck_test_key", "http://127.0.0.1:${server.port}")
        CatchDev.awaitOutboxIdleForTesting()
        CatchDev.reset() // and from nobody's user, metadata, trail or failed requests
    }

    @After
    fun tearDown() {
        CatchDev.isNetworkCaptureEnabled = false
        CatchDev.setEnvironment(null)
        CatchDev.reset()
        CatchDev.stopForTesting()
        runCatching { server.shutdown() }
    }

    // MARK: - Who it is from

    @Test
    fun theUserTheHostSetIsOnTheReport() {
        assertNull(send("from nobody yet").field("userId"))

        CatchDev.setUser("user-7", "seven@example.com")
        val first = send("from user 7")
        assertEquals("user-7", first.field("userId"))
        assertEquals("seven@example.com", first.field("email"))

        // setUserEmail changes the address and keeps the id.
        CatchDev.setUserEmail("new@example.com")
        val second = send("from user 7, at a new address")
        assertEquals("user-7", second.field("userId"))
        assertEquals("new@example.com", second.field("email"))

        CatchDev.setUser(null, null)
        val third = send("signed out")
        assertNull(third.field("userId"))
        assertNull(third.field("email"))
    }

    /**
     * The Contact field is the user answering for themselves, so what they type there goes on
     * that report instead of the address the host configured. Left blank, the host's stands.
     */
    @Test
    fun anAddressTypedInTheContactFieldReplacesTheConfiguredOneForThatReport() {
        CatchDev.setUser("user-7", "configured@example.com")

        assertEquals("typed@example.com", send("typed", contactEmail = "  typed@example.com ").field("email"))
        assertEquals("configured@example.com", send("left blank", contactEmail = "   ").field("email"))
        assertEquals("configured@example.com", send("field hidden", contactEmail = null).field("email"))
    }

    // MARK: - What the host adds

    @Test
    fun setMetadataReplacesTheMetadataAndPutMetadataAddsToIt() {
        CatchDev.setMetadata(mapOf("plan" to "pro"))
        CatchDev.putMetadata("cartId", "42")
        CatchDev.putMetadata("cartId", "43") // the same key again: its new value
        val merged = send("with a cart").meta()
        assertEquals("pro", merged.optString("plan"))
        assertEquals("43", merged.optString("cartId"))

        CatchDev.setMetadata(mapOf("only" to "this"))
        val replaced = send("after setMetadata").meta()
        assertEquals("this", replaced.optString("only"))
        assertFalse(replaced.has("plan"))
        assertFalse(replaced.has("cartId"))
    }

    @Test
    fun theEnvironmentTheHostNamedIsOnTheReport() {
        assertNull(send("before").field("environment"))

        CatchDev.setEnvironment("staging")
        assertEquals("staging", send("after").field("environment"))
    }

    // MARK: - What the SDK collects

    /** The last 20 screens, oldest first, each with when it was shown. */
    @Test
    fun aReportCarriesTheLastTwentyScreensVisited() {
        phone.open(MainActivity::class)
        val before = System.currentTimeMillis()
        for (n in 1..25) CatchDev.setScreen("Screen $n")
        val after = System.currentTimeMillis()

        val trail = send("after 25 screens").meta().getJSONArray("catchdev.breadcrumbs")

        assertEquals(20, trail.length())
        assertEquals("Screen 6", trail.getJSONObject(0).getString("screen"))
        assertEquals("Screen 25", trail.getJSONObject(19).getString("screen"))
        for (n in 0 until 20) {
            val time = Timestamps.parse(trail.getJSONObject(n).getString("time"))
            assertTrue("$time is not from $before to $after", time in before..after)
        }
    }

    /**
     * Failed requests are the host app's own traffic, so nothing is kept or sent until the host
     * turns capture on. Then a report carries the last 20, redacted.
     */
    @Test
    fun failedRequestsAreKeptAndSentOnlyWhileTheHostHasCaptureOn() {
        CatchDev.recordFailedRequest("GET", "https://api.example.com/before", 500)
        assertFalse(send("capture off").meta().has("catchdev.failedRequests"))

        CatchDev.isNetworkCaptureEnabled = true
        assertFalse("what failed while capture was off was never kept", send("just turned on").meta().has("catchdev.failedRequests"))

        for (n in 1..25) CatchDev.recordFailedRequest("post", "https://api.example.com/orders/$n?token=SECRET", 503)
        val body = send("capture on")
        val sent = body.meta().getJSONArray("catchdev.failedRequests")
        assertEquals(20, sent.length())
        assertEquals("https://api.example.com/orders/6", sent.getJSONObject(0).getString("url"))
        assertEquals("https://api.example.com/orders/25", sent.getJSONObject(19).getString("url"))
        assertEquals("POST", sent.getJSONObject(19).getString("method"))
        assertEquals(503, sent.getJSONObject(19).getInt("status"))
        assertFalse("a query string left the device", body.text.contains("SECRET"))

        CatchDev.isNetworkCaptureEnabled = false
        assertFalse(send("capture off again").meta().has("catchdev.failedRequests"))
    }

    // MARK: - Helpers

    /** The multipart body of one report, as the backend would receive it. */
    private class Sent(val text: String) {
        /** One text field, or null when the report has no such field. */
        fun field(name: String): String? {
            val marker = "name=\"$name\"\r\n\r\n"
            if (!text.contains(marker)) return null
            return text.substringAfter(marker).substringBefore("\r\n")
        }

        fun meta() = JSONObject(field("meta") ?: throw AssertionError("the report has no meta field"))
    }

    /** Submit like the reporter does, wait for the delivery, and return what was sent. */
    private fun send(message: String, contactEmail: String? = null): Sent {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_ok\"}"))
        val done = CountDownLatch(1)
        CatchDev.submit(message = message, contactEmail = contactEmail) { done.countDown() }
        assertTrue("submit did not complete", done.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        val sent = Sent(server.takeRequest(5, TimeUnit.SECONDS)?.body?.readUtf8() ?: throw AssertionError("nothing was sent"))
        assertEquals(message, sent.field("message"))
        return sent
    }
}
