package dev.catchdev

import android.content.Context
import android.os.SystemClock
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.Matcher
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Sends one report through the real reporter to a real Catch backend, the way a person would:
 * from a host screen, type a note, tap Send with the keyboard still up, see "Report sent".
 *
 * Skipped unless the run is given a backend as instrumentation arguments: `catchE2eEndpoint`,
 * `catchE2eKey` and optionally `catchE2eRun` (an id the job looks for in what was stored). The
 * monorepo's SDK e2e job starts a local backend, forwards its ports with `adb reverse`, runs
 * this class, then checks what the backend stored for the run.
 */
@RunWith(AndroidJUnit4::class)
class RealBackendTest {

    @Test
    fun sendsAReportToARealBackend() {
        val args = InstrumentationRegistry.getArguments()
        val endpoint = args.getString("catchE2eEndpoint").orEmpty()
        val key = args.getString("catchE2eKey").orEmpty()
        assumeTrue("no backend given (catchE2eEndpoint, catchE2eKey)", endpoint.isNotEmpty() && key.isNotEmpty())
        val run = args.getString("catchE2eRun")?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()

        val context = ApplicationProvider.getApplicationContext<Context>()
        CatchDev.start(context, key, endpoint)
        CatchDev.clearOutboxForTesting()
        CatchDev.setUser("e2e-user", null)
        CatchDev.setMetadata(mapOf("e2eRun" to run))
        CatchDev.setEnvironment("e2e")

        // A host app's screen to report from, so the report carries a real screenshot and
        // screen name, as one from a customer's app would.
        ActivityScenario.launch(CaptureHostActivity::class.java).use {
            CatchDev.presentReporter()
            waitUntilShown(withTagValue(equalTo("catchdev.reporter.message" as Any)), 15_000)
            onView(withTagValue(equalTo("catchdev.reporter.message" as Any)))
                .perform(click(), typeText("SDK e2e $run: a report from the Android test app"))
            onView(withTagValue(equalTo("catchdev.reporter.send" as Any))).perform(click())
            // The send runs off the main thread, where Espresso doesn't wait for it.
            waitUntilShown(withText("Report sent"), 90_000)
        }
    }

    private fun waitUntilShown(matcher: Matcher<View>, timeoutMs: Long) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            try {
                onView(matcher).check(matches(isDisplayed()))
                return
            } catch (error: Throwable) {
                if (SystemClock.uptimeMillis() > deadline) throw error
                SystemClock.sleep(250)
            }
        }
    }
}
