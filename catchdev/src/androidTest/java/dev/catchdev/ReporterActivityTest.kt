package dev.catchdev

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * End-to-end UI tests, mirroring the iOS XCUITest suite: submit → dismiss, cancel → dismiss,
 * empty → stays open. The network is stubbed with a real local MockWebServer.
 */
@RunWith(AndroidJUnit4::class)
class ReporterActivityTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        CatchDev.start(context, "test-key", server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun submitSendsReportAndDismisses() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_test\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            onView(withId(R.id.catchdev_message))
                .perform(typeText("Login is broken on this screen"), closeSoftKeyboard())
            onView(withId(R.id.catchdev_send)).perform(click())

            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            assertEquals("/api/v1/feedback/report", request!!.path)
            assertEquals("test-key", request.getHeader("x-access-token"))

            val body = request.body.readUtf8()
            assertTrue(body.contains("name=\"message\"\r\n\r\nLogin is broken on this screen"))
            assertTrue(body.contains("name=\"platform\"\r\n\r\nandroid"))
            assertTrue(body.contains("name=\"sdk\"\r\n\r\ncatchdev-android"))

            assertFinishes(scenario)
        }
    }

    @Test
    fun cancelDismissesWithoutSubmitting() {
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            onView(withId(R.id.catchdev_cancel)).perform(click())
            assertFinishes(scenario)
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        }
    }

    @Test
    fun emptyMessageStaysOpen() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            onView(withId(R.id.catchdev_send)).perform(click())
            onView(withId(R.id.catchdev_message)).check(matches(isDisplayed()))
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        }
    }

    private fun assertFinishes(scenario: ActivityScenario<ReporterActivity>) {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            if (scenario.state == Lifecycle.State.DESTROYED) return
            Thread.sleep(100)
        }
        fail("Reporter did not dismiss")
    }
}
