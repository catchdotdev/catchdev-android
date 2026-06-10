package dev.catch.catchdev

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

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
    fun submitsFeedback() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"id\":\"fb_test\"}"))
        ActivityScenario.launch(ReporterActivity::class.java).use {
            onView(withId(R.id.catchdev_message))
                .perform(typeText("Login is broken on this screen"), closeSoftKeyboard())
            onView(withId(R.id.catchdev_send)).perform(click())

            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            assertEquals("/api/v1/feedback/report", request!!.path)
            assertEquals("test-key", request.getHeader("x-access-token"))
        }
    }

    @Test
    fun emptyMessageDoesNotSubmit() {
        ActivityScenario.launch(ReporterActivity::class.java).use {
            onView(withId(R.id.catchdev_send)).perform(click())
            assertNull(server.takeRequest(1, TimeUnit.SECONDS))
        }
    }
}
