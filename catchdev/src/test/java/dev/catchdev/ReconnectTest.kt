package dev.catchdev

import android.content.Context
import android.net.ConnectivityManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A report that could not be delivered goes out when the network comes back, without the app
 * being restarted: `start` asks Android to tell it (the default-network callback), and being
 * told sends what is queued.
 *
 * `CatchDev` asks once per process, and in this JVM an earlier test's `start` may have asked
 * already, of an application that is gone. So this test clears the private flag that remembers,
 * and `start` asks again, of this test's own connectivity manager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReconnectTest {
    /** (success, feedbackId, error) as handed to the host's listener, in order. */
    private val heard = CopyOnWriteArrayList<Triple<Boolean, String?, Throwable?>>()

    private lateinit var server: MockWebServer
    private lateinit var context: Context

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        context = ApplicationProvider.getApplicationContext()
        CatchDev.stopForTesting()
        forgetThatConnectivityIsWatched()
        CatchDev.setOnFeedbackSentListener { success, feedbackId, error -> heard += Triple(success, feedbackId, error) }
        CatchDev.start(context, "ck_test_key", "http://127.0.0.1:${server.port}")
        CatchDev.awaitOutboxIdleForTesting()
    }

    @After
    fun tearDown() {
        CatchDev.setOnFeedbackSentListener(null)
        CatchDev.reset()
        CatchDev.stopForTesting()
        runCatching { server.shutdown() }
    }

    @Test
    fun aQueuedReportGoesOutWhenTheNetworkComesBack() {
        server.enqueue(MockResponse().setResponseCode(503)) // not now: queued
        assertEquals(OutboxDelivery.Outcome.Queued, submit("written with no way out"))
        idle()
        assertTrue("queued is not an outcome", heard.isEmpty())

        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_back_online\"}"))
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val asked = shadowOf(manager).networkCallbacks
        assertEquals("start() asked to be told when a network is available", 1, asked.size)
        asked.single().onAvailable(manager.activeNetwork ?: ShadowNetwork.newInstance(1))

        awaitListener(1)
        assertEquals(Triple(true, "fb_back_online", null), heard.single())
        val refused = server.takeRequest().body.readUtf8()
        val delivered = server.takeRequest().body.readUtf8()
        assertTrue(delivered.contains("name=\"message\"\r\n\r\nwritten with no way out\r\n"))
        assertEquals("the same report both times, so the backend can tell", reportId(refused), reportId(delivered))
    }

    // MARK: - Helpers

    private fun forgetThatConnectivityIsWatched() {
        CatchDev::class.java.getDeclaredField("connectivityWatched").apply { isAccessible = true }.setBoolean(null, false)
    }

    private fun reportId(body: String) = body.substringAfter("name=\"reportId\"\r\n\r\n").substringBefore("\r\n")

    /** Submit like the reporter does, and wait for the delivery worker to finish with it. */
    private fun submit(message: String): OutboxDelivery.Outcome {
        val done = CountDownLatch(1)
        var outcome: OutboxDelivery.Outcome? = null
        CatchDev.submit(message = message) {
            outcome = it
            done.countDown()
        }
        assertTrue("submit did not complete", done.await(10, TimeUnit.SECONDS))
        return outcome!!
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitListener(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && heard.size < count) {
            idle()
            Thread.sleep(25)
        }
        idle()
        assertEquals("the listener never fired", count, heard.size)
    }
}
