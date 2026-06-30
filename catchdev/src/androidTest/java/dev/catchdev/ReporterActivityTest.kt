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
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.hamcrest.CoreMatchers.equalTo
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
 * End-to-end UI tests for the redesigned reporter (Espresso + a real local MockWebServer),
 * mirroring the iOS XCUITest interaction suite. The new reporter is built programmatically,
 * so views are found by their `tag` (the `catchdev.reporter.*` accessibility ids).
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
    fun submitSendsReportWithDefaultsAndShowsSuccess() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_test\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.message").perform(typeText("Login is broken on this screen"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            assertEquals("/api/v1/feedback/report", request!!.path)
            assertEquals("test-key", request.getHeader("x-access-token"))
            val body = request.body.readUtf8()
            assertTrue(body.contains("name=\"message\"\r\n\r\nLogin is broken on this screen"))
            assertTrue(body.contains("name=\"type\"\r\n\r\nfeedback"))
            assertTrue(body.contains("name=\"sdk\"\r\n\r\ncatchdev-android"))
            assertTrue(body.contains("catchdev.sessionId"))

            // Success overlay appears; Done dismisses the reporter.
            waitForTag("catchdev.reporter.success.done")
            tag("catchdev.reporter.success.done").perform(click())
            assertFinishes(scenario)
        }
    }

    @Test
    fun bugTabSendsBugTypeWithSeverity() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_bug\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.tab.bug").perform(click())
            tag("catchdev.reporter.severity.blocks").perform(click())
            tag("catchdev.reporter.message").perform(typeText("Crash on launch"), closeSoftKeyboard())
            tag("catchdev.reporter.send").perform(click())

            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            val body = request!!.body.readUtf8()
            assertTrue(body.contains("name=\"type\"\r\n\r\nbug"))
            assertTrue(body.contains("name=\"severity\"\r\n\r\nblocks"))
        }
    }

    @Test
    fun cancelDismissesWithoutSubmitting() {
        ActivityScenario.launch(ReporterActivity::class.java).use { scenario ->
            tag("catchdev.reporter.cancel").perform(click())
            assertFinishes(scenario)
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        }
    }

    @Test
    fun emptyMessageStaysOpen() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            tag("catchdev.reporter.send").perform(click())
            tag("catchdev.reporter.message").check(matches(isDisplayed()))
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        }
    }

    // MARK: - Helpers

    private fun tag(value: String) = onView(withTagValue(equalTo(value as Any)))

    private fun waitForTag(value: String, timeoutMs: Long = 5000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                tag(value).check(matches(isDisplayed()))
                return
            } catch (_: Throwable) {
                Thread.sleep(100)
            }
        }
        tag(value).check(matches(isDisplayed()))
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
