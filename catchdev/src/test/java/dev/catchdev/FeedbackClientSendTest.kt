package dev.catchdev

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/** Exercises FeedbackClient.send over a real local MockWebServer (Robolectric for org.json). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedbackClientSendTest {
    private lateinit var server: MockWebServer
    private val directExecutor = Executor { it.run() } // run synchronously in the test

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun config() = Configuration("k", server.url("/").toString().trimEnd('/'))
    private fun client() = FeedbackClient(executor = directExecutor, boundaryProvider = { "B" })

    private fun send(): Result<String> {
        var result: Result<String>? = null
        client().send(FeedbackReport("hi"), config()) { result = it }
        return result!!
    }

    @Test
    fun successParsesId() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_123\"}"))
        assertEquals("fb_123", send().getOrNull())
    }

    @Test
    fun malformedBodyYieldsEmptyId() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))
        assertEquals("", send().getOrNull())
    }

    @Test
    fun serverErrorSurfaces() {
        server.enqueue(MockResponse().setResponseCode(401))
        val error = send().exceptionOrNull()
        assertTrue(error is CatchDevError.Server)
        assertEquals(401, (error as CatchDevError.Server).status)
    }

    /**
     * The API answers with a redirect to another host. It is a failed send — and the other host,
     * which would have been handed the report and its `x-access-token`, hears nothing.
     */
    @Test
    fun aRedirectIsAFailedSendAndIsNotFollowed() {
        val elsewhere = MockWebServer()
        elsewhere.start()
        elsewhere.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_from_elsewhere\"}"))
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", elsewhere.url("/api/v1/feedback/report")))

        val error = send().exceptionOrNull()

        assertEquals(302, (error as CatchDevError.Server).status)
        assertEquals(0, elsewhere.requestCount)
        assertEquals("not retried either: a redirect is the server's answer", 1, server.requestCount)
        elsewhere.shutdown()
    }

    @Test
    fun retriesOnceThenSucceeds() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"after_retry\"}"))
        assertEquals("after_retry", send().getOrNull())
    }
}
