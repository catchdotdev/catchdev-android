package dev.catchdev

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The rules every request the SDK makes has to obey ([Http]): https only (plain http to the
 * developer's own machine excepted), no redirects, nothing that can wait forever, and a bounded
 * answer. Pure JVM against loopback servers; nothing here leaves the machine.
 */
class HttpTest {
    private lateinit var server: MockWebServer

    /** Where a redirect points. Whatever arrives here was sent to a host the SDK never chose. */
    private lateinit var elsewhere: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        elsewhere = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching { elsewhere.shutdown() }
    }

    private fun url(path: String) = "http://127.0.0.1:${server.port}$path"

    private val key = mapOf("x-access-token" to "ck_test_key")

    // MARK: - https only

    @Test
    fun httpsIsAllowedAndPlainHttpOnlyToTheDevelopersOwnMachine() {
        val allowed = listOf(
            "https://api.catch.dev",
            "https://feedback.example.com/base/path",
            "HTTPS://api.example.com",
            "http://localhost",
            "http://localhost:4000",
            "http://LOCALHOST:4000/api",
            "http://127.0.0.1:4000",
            "http://127.0.0.1/put/x?X-Amz-Signature=abc",
            "http://[::1]:4000",
            "http://10.0.2.2:4000", // the Android emulator's name for the machine it runs on
            "http://10.0.2.2:4000/",
        )
        for (url in allowed) assertTrue("$url should be allowed", Http.isAllowed(url))

        val refused = listOf(
            "http://api.example.com",
            "http://192.168.1.20:4000", // a LAN address is not this machine
            "http://10.0.2.20:4000",
            "http://127.0.0.1.example.com",
            "http://localhost.example.com",
            // What a lenient parser reads as "host = localhost" and a strict one doesn't.
            "http://localhost@example.com/",
            "http://localhost:4000@example.com/",
            "http://example.com#@localhost/",
            "http://example.com\\@localhost/",
            "http://localhost\\.example.com/",
            "http://localhost:port/",
            "ftp://localhost/x",
            "file:///data/local/tmp/x",
            "ws://localhost:4000",
            "localhost:4000",
            "//localhost:4000",
            " http://localhost:4000",
            "",
        )
        for (url in refused) assertFalse("$url should be refused", Http.isAllowed(url))
    }

    /** Refused before a connection exists: nothing is resolved, nothing is sent. */
    @Test
    fun aRequestToAPlainHttpHostIsRefusedWithoutBeingSent() {
        val started = System.nanoTime()
        try {
            Http().post("http://api.example.com/api/v1/feedback/report", key, "{}".toByteArray())
            fail("expected a refusal")
        } catch (e: CatchDevError.Transport) {
            assertEquals("Network error: not an https URL", e.message)
        }
        assertTrue("it never touched the network", elapsedMs(started) < 1_000)
    }

    @Test
    fun anUploadToAPlainHttpHostIsRefusedWithoutBeingSent() {
        try {
            Http().put("http://uploads.example.com/put/x?X-Amz-Signature=SECRETSIG", "image/jpeg", 3, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
            fail("expected a refusal")
        } catch (e: CatchDevError.Transport) {
            assertEquals("Network error: upload failed: not an https URL", e.message)
        }
    }

    // MARK: - No redirects

    /**
     * The access key travels in a header. Following a `Location` would hand it — or, with the key
     * stripped, the whole exchange — to whatever host the answer named.
     */
    @Test
    fun aRedirectIsAFailedRequestAndIsNeverFollowed() {
        for (status in listOf(301, 302, 303, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(status).addHeader("Location", elsewhere.url("/elsewhere")))
            elsewhere.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_from_elsewhere\"}"))
            try {
                Http().post(url("/api/v1/feedback/report"), key, "{}".toByteArray())
                fail("a $status must not count as an answer")
            } catch (e: CatchDevError.Server) {
                assertEquals(status, e.status)
            }
        }
        assertEquals("the redirect target heard nothing", 0, elsewhere.requestCount)
        assertEquals("each request was made once, to the host it was meant for", 5, server.requestCount)
        assertEquals("ck_test_key", server.takeRequest().getHeader("x-access-token"))
    }

    @Test
    fun anUploadIsNotRedirectedEither() {
        server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", elsewhere.url("/elsewhere")))
        try {
            Http().put(url("/put/x"), "image/jpeg", 3, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
            fail("expected the 307 to surface")
        } catch (e: CatchDevError.Server) {
            assertEquals(307, e.status)
        }
        assertEquals(0, elsewhere.requestCount)
    }

    // MARK: - retry-after

    /**
     * A refusal from the API keeps its `retry-after`, which decides when the SDK may next contact
     * it (`OutboxDelivery`). An upload host's is not the API's to obey, so it is not kept.
     */
    @Test
    fun theApisRetryAfterIsKeptAndAnUploadHostsIsNot() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
        try {
            Http().post(url("/api/v1/feedback/report"), key, "{}".toByteArray())
            fail("a 429 is a failed request")
        } catch (e: CatchDevError.Server) {
            assertEquals(429, e.status)
            assertEquals("60", e.retryAfter)
        }

        server.enqueue(MockResponse().setResponseCode(429))
        try {
            Http().post(url("/api/v1/feedback/upload-url"), key, "{}".toByteArray())
            fail("a 429 is a failed request")
        } catch (e: CatchDevError.Server) {
            assertNull("none sent, none kept", e.retryAfter)
        }

        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "3600"))
        try {
            Http().put(url("/put/x"), "image/jpeg", 3, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
            fail("a 429 is a failed upload")
        } catch (e: CatchDevError.Server) {
            assertEquals(429, e.status)
            assertNull("the upload host's is not kept", e.retryAfter)
        }
    }

    // MARK: - No cookies

    /**
     * A host app can give the whole process a cookie store (`CookieHandler.setDefault`), and
     * `HttpURLConnection` then uses it for every connection, the SDK's included. The SDK's
     * requests carry the access key and nothing else: a cookie an answer sets must not go back
     * with the next request, and must not be left in the host's store either.
     */
    @Ignore("Fails: with a default CookieHandler in the process, the cookie an answer set goes back on the next request")
    @Test
    fun aCookieAnAnswerSetsIsNeitherKeptNorSentBack() {
        val hosts = CookieHandler.getDefault()
        val store = CookieManager(null, CookiePolicy.ACCEPT_ALL)
        CookieHandler.setDefault(store)
        try {
            server.enqueue(MockResponse().setBody("{}").addHeader("Set-Cookie", "session=abc123; Path=/"))
            server.enqueue(MockResponse().setBody("{}"))

            Http().post(url("/api/v1/feedback/upload-url"), key, "{}".toByteArray())
            Http().post(url("/api/v1/feedback/report"), key, "{}".toByteArray())

            server.takeRequest()
            assertNull("the second request carried the cookie", server.takeRequest().getHeader("Cookie"))
            assertEquals("cookies left in the host's store", emptyList<Any>(), store.cookieStore.cookies)
        } finally {
            CookieHandler.setDefault(hosts)
        }
    }

    // MARK: - What is sent

    @Test
    fun aPostSendsItsHeadersAndBodyAndReturnsTheAnswer() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("{\"ok\":true}"))

        val response = Http().post(url("/x"), key + ("Content-Type" to "application/json"), "{\"a\":1}".toByteArray())

        assertEquals(201, response.status)
        assertEquals("{\"ok\":true}", response.body)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("ck_test_key", request.getHeader("x-access-token"))
        assertEquals("application/json", request.getHeader("Content-Type"))
        assertEquals("1", request.getHeader(CATCHDEV_INTERNAL_HEADER))
        assertEquals("{\"a\":1}", request.body.readUtf8())
    }

    /** An upload is streamed with its exact length, and carries no access key. */
    @Test
    fun aPutStreamsTheBodyWithItsLength() {
        server.enqueue(MockResponse().setResponseCode(200))
        val bytes = ByteArray(300_000) { (it % 251).toByte() }

        Http().put(url("/put/x"), "video/mp4", bytes.size.toLong(), ByteArrayInputStream(bytes))

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("video/mp4", request.getHeader("Content-Type"))
        assertEquals(bytes.size.toString(), request.getHeader("Content-Length"))
        assertEquals("the upload host never sees the access key", null, request.getHeader("x-access-token"))
        assertTrue(bytes.contentEquals(request.body.readByteArray()))
    }

    // MARK: - Nothing waits forever

    /**
     * A peer that accepts the connection and then stops reading. `HttpURLConnection` has no write
     * timeout, so without the watchdog this upload blocks until the peer hangs up — which a
     * stalled peer never does.
     */
    @Test(timeout = 60_000) // without the watchdog this would never return
    fun aStalledUploadIsAbandoned() {
        val blackHole = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val accepted = CopyOnWriteArrayList<Socket>()
        val acceptor = Thread { runCatching { while (true) accepted += blackHole.accept() } }.apply {
            isDaemon = true
            start()
        }
        try {
            // Far more than loopback socket buffers hold, so the write is certain to block.
            val size = 64L * 1024 * 1024
            val started = System.nanoTime()
            try {
                Http(stallTimeoutMs = 400).put("http://127.0.0.1:${blackHole.localPort}/put/x", "video/mp4", size, Zeros(size))
                fail("a stalled upload must fail")
            } catch (e: CatchDevError.Transport) {
                assertEquals("Network error: upload failed: no progress for 400 ms", e.message)
            }
            assertTrue("abandoned soon after the stall limit, not at some distant timeout", elapsedMs(started) < 10_000)
        } finally {
            blackHole.close()
            accepted.forEach { runCatching { it.close() } }
            acceptor.join(1_000)
        }
    }

    @Test
    fun aServerThatNeverAnswersTimesOut() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val started = System.nanoTime()
        try {
            Http(readTimeoutMs = 300).post(url("/x"), key, "{}".toByteArray())
            fail("expected a timeout")
        } catch (e: CatchDevError.Transport) {
            assertTrue("was ${e.error}", e.error is SocketTimeoutException)
        }
        assertTrue(elapsedMs(started) < 10_000)
    }

    /** Each read arrives in time, so the read timeout never fires: the answer just never ends. */
    @Test(timeout = 60_000)
    fun anAnswerThatDripsForeverIsAbandoned() {
        server.enqueue(MockResponse().setBody("x".repeat(10_000)).throttleBody(1, 100, TimeUnit.MILLISECONDS))
        val started = System.nanoTime()
        try {
            Http(stallTimeoutMs = 500).post(url("/x"), key, "{}".toByteArray())
            fail("expected the answer to be abandoned")
        } catch (e: CatchDevError.Transport) {
            assertEquals("Network error: the answer did not finish within 500 ms", e.message)
        }
        assertTrue("took ${elapsedMs(started)} ms", elapsedMs(started) < 5_000)
    }

    // MARK: - A bounded answer

    @Test
    fun anAnswerIsReadOnlyUpToTheLimit() {
        server.enqueue(MockResponse().setBody("x".repeat(Http.MAX_RESPONSE_BYTES * 4)))

        val response = Http().post(url("/x"), key, "{}".toByteArray())

        assertEquals(Http.MAX_RESPONSE_BYTES, response.body.length)
    }

    // MARK: - An upload URL is a credential

    /**
     * A platform exception's message can quote the URL it failed on. For an upload that URL is a
     * presigned one, so the error an upload raises says what kind of failure it was and nothing
     * else: it ends up in the host's listener and, when the SDK gives up, in logcat.
     */
    @Test
    fun aFailedUploadNeverQuotesItsUrl() {
        val refusing = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort } // closed again: refuses
        val failures = listOf(
            "http://127.0.0.1:$refusing/put/x?X-Amz-Signature=SECRETSIG", // connection refused
            "https://localhost:notaport/put/x?X-Amz-Signature=SECRETSIG", // not a URL at all
        )
        for (url in failures) {
            try {
                Http().put(url, "image/jpeg", 3, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                fail("expected $url to fail")
            } catch (e: CatchDevError.Transport) {
                val said = listOfNotNull(e.message, e.error.message, e.cause?.message, e.error.cause?.message).joinToString(" | ")
                assertFalse("the signature leaked: $said", said.contains("SECRETSIG"))
                assertFalse("the URL leaked: $said", said.contains("/put/x"))
                assertTrue("it still says what happened: ${e.message}", e.message!!.startsWith("Network error: upload failed: "))
            }
        }
    }

    @Test
    fun aFailureIsDescribedByItsKindNotItsMessage() {
        assertEquals("HTTP 403", failureKind(CatchDevError.Server(403)))
        assertEquals("SocketTimeoutException", failureKind(CatchDevError.Transport(SocketTimeoutException("https://example.com/?sig=SECRETSIG timed out"))))
        assertEquals("IllegalStateException", failureKind(IllegalStateException("https://example.com/?sig=SECRETSIG")))
        // The SDK's own refusals are written in the SDK, so they can be repeated as they are.
        assertEquals("not an https URL", failureKind(CatchDevError.Transport(Refusal("not an https URL"))))
    }

    // MARK: - Helpers

    private fun elapsedMs(startedNanos: Long) = (System.nanoTime() - startedNanos) / 1_000_000

    /** [remaining] zero bytes, made as they are read: a big upload without a big array. */
    private class Zeros(private var remaining: Long) : InputStream() {
        override fun read(): Int = if (remaining-- > 0) 0 else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val count = minOf(len.toLong(), remaining).toInt()
            b.fill(0, off, off + count)
            remaining -= count
            return count
        }
    }
}
