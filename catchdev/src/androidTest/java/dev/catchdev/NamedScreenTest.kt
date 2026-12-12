package dev.catchdev

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.FailureHandler
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.startsWith
import org.hamcrest.Matcher
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * [CatchDev.setScreen] with Android itself bringing the activities up, on every version the SDK
 * supports. `SetScreenTest` has all the rules, on the JVM; these are the cases that rest on what
 * the platform does, and in which order. Each reads the answer off a report sent from the screen
 * the user ends on.
 */
@RunWith(AndroidJUnit4::class)
class NamedScreenTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        // Not what this is about, and the hint's request for its config would take the answer
        // queued for a report (see ReporterActivityTest).
        CatchDev.isShakeHintEnabled = false
        CatchDev.start(context, "test-key", server.url("/").toString())
        CatchDev.clearOutboxForTesting()
        CatchDev.reset() // the trail is the process's, and an earlier test may have left one
        CatchDev.isScreenshotAttachmentEnabled = false // a report is one request then
    }

    @After
    fun tearDown() {
        CatchDev.isScreenshotAttachmentEnabled = true
        CatchDev.isShakeHintEnabled = true
        server.shutdown()
    }

    /**
     * In `onCreate` no activity is showing yet. The name is the new one's all the same, and the
     * first in the trail. Closing the reporter resumes the screen, which is not another visit.
     */
    @Test
    fun aNameGivenInOnCreateIsTheScreensFromTheStartAndAfterTheReporter() {
        launch("Cart").use {
            assertReport(from = "Cart", "Cart")
            assertReport(from = "Cart", "Cart")
        }
    }

    /** Turning the phone puts another activity in the old one's place. It is the same screen. */
    @Test
    fun theNameStaysWhenThePhoneIsTurned() {
        launch("Cart").use { scenario ->
            CatchDev.setScreen("Receipt")
            turn(scenario)
            turn(scenario) // and back
            waitUntilShown(withText("Close Cart"))

            assertReport(from = "Receipt", "Cart", "Receipt")
        }
    }

    /**
     * Android hands over a result before it resumes the screen, and before Android 9 even before
     * it starts it: the last to show was the screen that gave the result.
     */
    @Test
    fun aNameGivenOnAResultIsTheScreensThatGetsIt() = payAndComeBack(NamedHostActivity::class.java)

    /** The cart shows through this one, so Android hasn't stopped it and doesn't start it again. */
    @Test
    fun aNameGivenOnAResultFromATranslucentScreenIsNotThatOnes() = payAndComeBack(TranslucentHostActivity::class.java)

    /** Neither screen closes here, so only the order in which Android calls says whose name it is. */
    @Test
    fun aNameGivenInOnNewIntentIsTheScreensThatComesBackToTheFront() {
        assumeTrue(
            "before Android 9 the new intent comes before anything that tells which screen is coming back",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P,
        )
        launch("Home").use { scenario ->
            scenario.onActivity { it.startActivity(Intent(it, CaptureHostActivity::class.java)) }
            waitUntil { assertEquals("covered, and so stopped", Lifecycle.State.CREATED, scenario.state) }
            scenario.onActivity {
                it.startActivity(NamedHostActivity.intent(it, "Offers").addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
            waitUntilShown(withText("Close Home"))

            assertReport(from = "Offers", "Home", "CaptureHostActivity", "Offers")
        }
    }

    // MARK: - Helpers

    private fun launch(name: String): ActivityScenario<NamedHostActivity> =
        ActivityScenario.launch(NamedHostActivity.intent(context, name))

    /** From the cart to [payment], and back with a result that makes the cart a receipt. */
    private fun payAndComeBack(payment: Class<out Activity>) {
        launch("Cart").use { scenario ->
            scenario.onActivity { it.startActivityForResult(NamedHostActivity.intent(it, "Payment", payment), 1) }
            waitUntilShown(withText("Close Payment"))
            onView(withText("Close Payment")).perform(click())
            waitUntilShown(withText("Close Cart"))

            assertReport(from = "Receipt", "Cart", "Payment", "Receipt")
        }
    }

    /** Turn the phone on its other side, and wait for the activity that comes in the old one's place. */
    private fun turn(scenario: ActivityScenario<NamedHostActivity>) {
        var before: Activity? = null
        scenario.onActivity {
            before = it
            val upright = it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            it.requestedOrientation =
                if (upright) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        waitUntil {
            var now: Activity? = null
            scenario.onActivity { now = it }
            assertNotSame("the activity is still the one from before", before, now)
        }
    }

    /**
     * Send a report from the screen in front, as a person does, and check which screen it says it
     * is [from], and the [trail] of screens visited before, oldest first. Ends back on the screen.
     */
    private fun assertReport(from: String, vararg trail: String) {
        server.enqueue(MockResponse().setBody("{\"id\":\"fb_1\"}"))
        // Closing a reporter isn't instant, and there is one at a time: ask until this one opens.
        waitUntil { quiet ->
            CatchDev.presentReporter()
            checkShown(tagged("catchdev.reporter.message"), quiet)
        }
        onView(tagged("catchdev.reporter.message")).perform(replaceText("From here"))
        onView(tagged("catchdev.reporter.send")).perform(click())
        val report = server.takeRequest(30, TimeUnit.SECONDS)
        assertNotNull("a report was sent", report)
        waitUntilShown(tagged("catchdev.reporter.success.done"))
        onView(tagged("catchdev.reporter.success.done")).perform(click())
        waitUntilShown(withText(startsWith("Close ")))

        val body = report!!.body.readUtf8()
        val breadcrumbs = JSONObject(field(body, "meta")!!).getJSONArray("catchdev.breadcrumbs")
        assertEquals(from, field(body, "screenName"))
        assertEquals(trail.toList(), List(breadcrumbs.length()) { breadcrumbs.getJSONObject(it).getString("screen") })
    }

    /** One text field of a multipart report, or null when the report has no such field. */
    private fun field(body: String, name: String): String? {
        val marker = "name=\"$name\"\r\n\r\n"
        if (!body.contains(marker)) return null
        return body.substringAfter(marker).substringBefore("\r\n")
    }

    private fun tagged(value: String): Matcher<View> = withTagValue(equalTo(value as Any))

    private fun waitUntilShown(matcher: Matcher<View>) = waitUntil { quiet -> checkShown(matcher, quiet) }

    private fun checkShown(matcher: Matcher<View>, quiet: Boolean) {
        val view = onView(matcher)
        (if (quiet) view.withFailureHandler(FailureHandler { error, _ -> throw error }) else view).check(matches(isDisplayed()))
    }

    /**
     * Try [look] until it passes. A look that is going to be repeated fails quietly: Espresso
     * otherwise writes the view hierarchy and a screenshot to the device for every failure,
     * which takes seconds each. The last one fails the way Espresso does, with all of that.
     */
    private fun waitUntil(look: (quiet: Boolean) -> Unit) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                look(true)
                return
            } catch (error: Throwable) {
                SystemClock.sleep(250)
            }
        }
        look(false)
    }
}
