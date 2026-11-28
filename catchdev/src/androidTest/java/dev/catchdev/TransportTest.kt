package dev.catchdev

import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The transport rules ([Http]) on a real Android runtime. The unit tests cover them on the JVM,
 * whose `HttpURLConnection` is a different implementation from Android's: what a redirect
 * carries, and whether closing a connection from another thread frees a blocked write, are
 * exactly the things that differ. Loopback servers only.
 */
@RunWith(AndroidJUnit4::class)
class TransportTest {
    private lateinit var server: MockWebServer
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

    /**
     * `HttpURLConnection` follows redirects unless told not to. Whatever it would carry along,
     * the request must never be repeated to a host the SDK did not choose.
     */
    @Test
    fun aRedirectIsNotFollowedAndTheAccessKeyStaysHome() {
        for (status in listOf(301, 302, 303, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(status).addHeader("Location", elsewhere.url("/elsewhere")))
            elsewhere.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_from_elsewhere\"}"))
            try {
                Http().post("http://127.0.0.1:${server.port}/api/v1/feedback/report", mapOf("x-access-token" to "ck_test_key"), "{}".toByteArray())
                fail("a $status must not count as an answer")
            } catch (e: CatchDevError.Server) {
                assertEquals(status, e.status)
            }
        }
        assertEquals("the redirect target heard nothing", 0, elsewhere.requestCount)
        assertEquals(5, server.requestCount)
    }

    @Test
    fun anUploadIsNotRedirectedEither() {
        server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", elsewhere.url("/elsewhere")))
        try {
            Http().put("http://127.0.0.1:${server.port}/put/x", "image/jpeg", 3, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
            fail("expected the 307 to surface")
        } catch (e: CatchDevError.Server) {
            assertEquals(307, e.status)
        }
        assertEquals(0, elsewhere.requestCount)
    }

    /**
     * A peer that accepts the connection and never reads. `HttpURLConnection` offers no write
     * timeout, so without the watchdog this upload blocks for as long as the peer stays connected.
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
            val size = 64L * 1024 * 1024 // far more than loopback socket buffers hold
            val started = System.nanoTime()
            try {
                Http(stallTimeoutMs = 1_000).put("http://127.0.0.1:${blackHole.localPort}/put/x", "video/mp4", size, Zeros(size))
                fail("a stalled upload must fail")
            } catch (e: CatchDevError.Transport) {
                assertEquals("Network error: upload failed: no progress for 1000 ms", e.message)
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("abandoned after $elapsedMs ms", elapsedMs < 15_000)
        } finally {
            blackHole.close()
            accepted.forEach { runCatching { it.close() } }
            acceptor.join(1_000)
        }
    }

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
