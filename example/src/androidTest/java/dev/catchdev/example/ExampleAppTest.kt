package dev.catchdev.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.FailureHandler
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.Matcher
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The SDK as an app has it: a dependency of an application, started by that application's own
 * code, in a build R8 has shrunk and renamed with the rules the library ships and none of the
 * app's own (the `minified` build type). Every other on-device test runs inside the library's
 * own test APK, which is none of those.
 *
 * The app is launched with a key and an endpoint, as `adb shell am start` would give them, so
 * nothing here can reach catch.dev: one test sends to a server of its own on the device. With a
 * real backend as instrumentation arguments (`catchE2eEndpoint`, `catchE2eKey` and optionally
 * `catchE2eRun`) another sends a report to that, and the monorepo's SDK e2e job runs the check
 * named in the `check:` comment above it against what the backend stored.
 */
@RunWith(AndroidJUnit4::class)
class ExampleAppTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /**
     * Tap the app's button, mark up the screenshot, type, Send: the reporter opens over CafeFinder,
     * uploads the screenshot it took of the app's screen, and the report says what the app's own
     * code set.
     */
    @Test
    fun aReportSentFromTheAppCarriesItsScreenshotAndWhatTheAppSet() {
        val server = startServer()
        try {
            launchApp("test-key", server.url("/").toString()).use {
                onView(withText("Send feedback")).perform(click())
                waitUntilShown(tagged("catchdev.reporter.message"), 30_000)
                // The app's screen is attached: only a screenshot has the pencil. The pencil opens
                // the annotator, the library's other screen, and Done hands the image back.
                tag("catchdev.reporter.attachment.edit.0").perform(scrollTo()).check(matches(isDisplayed())).perform(click())
                waitUntilShown(tagged("catchdev.annotate.done"), 15_000)
                tag("catchdev.annotate.done").perform(click())
                waitUntilShown(tagged("catchdev.reporter.message"), 15_000)
                tag("catchdev.reporter.message").perform(scrollTo(), click(), typeText("The list is empty"))
                tag("catchdev.reporter.send").perform(click())
                // The send runs off the main thread, where Espresso doesn't wait for it.
                waitUntilShown(withText("Report sent"), 60_000)
                onView(withText("fb_example")).check(matches(isDisplayed()))

                val mint = server.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals("/api/v1/feedback/upload-url", mint.path)
                assertEquals("test-key", mint.getHeader("x-access-token"))
                val asked = JSONObject(mint.body.readUtf8())
                assertEquals("screenshot", asked.getString("kind"))
                assertEquals("image/jpeg", asked.getString("contentType"))

                val upload = server.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals("PUT", upload.method)
                assertEquals("/upload/shot", upload.path)
                assertEquals("image/jpeg", upload.getHeader("Content-Type"))
                assertNull("the upload host never sees the access key", upload.getHeader("x-access-token"))
                assertEquals(asked.getLong("size"), upload.bodySize)
                assertTrue("a screenshot of a real screen, not an empty image", upload.bodySize > 1_000)

                val report = server.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals("/api/v1/feedback/report", report.path)
                assertEquals("test-key", report.getHeader("x-access-token"))
                val body = report.body.readUtf8()
                assertEquals("The list is empty", field(body, "message"))
                assertEquals("android", field(body, "platform"))
                assertEquals("catchdev-android", field(body, "sdk"))
                assertEquals("development", field(body, "environment"))
                assertEquals("Nearby", field(body, "screenName"))
                assertEquals("1.0", field(body, "appVersion"))
                val attachments = JSONArray(field(body, "attachments") ?: "[]")
                assertEquals(1, attachments.length())
                assertEquals("feedback/uploads/shot.jpg", attachments.getJSONObject(0).getString("key"))
                assertEquals("screenshot", attachments.getJSONObject(0).getString("kind"))
                assertTrue("it went through the annotator", attachments.getJSONObject(0).optBoolean("annotated"))

                tag("catchdev.reporter.success.done").perform(click())
                waitUntilShown(withText("Kiln Coffee"), 10_000)
            }
        } finally {
            server.shutdown()
        }
    }

    /**
     * CafeFinder shows a café in the same activity as the list of cafés, and says so to the SDK.
     * The report is from the café, and the user got there from the list.
     */
    @Test
    fun aReportSentFromASecondScreenOfTheSameActivityHasTheNameTheAppGaveIt() {
        val server = startServer()
        try {
            launchApp("test-key", server.url("/").toString()).use {
                onView(withText("Kiln Coffee")).perform(click())
                val body = sendReport(server, "The menu is out of date")
                assertEquals("Cafe", field(body, "screenName"))
                // Before these come the screens of the tests that ran earlier in this process.
                assertEquals(listOf("Nearby", "Cafe"), trail(body).takeLast(2))
                waitUntilShown(withText("Back to Nearby"), 10_000)
            }
        } finally {
            server.shutdown()
        }
    }

    /**
     * Ana signs in, and her report says it is hers. She signs out, and the next report says nothing
     * of her.
     */
    @Test
    fun aReportSaysWhoSentItUntilTheySignOut() {
        val server = startServer()
        try {
            launchApp("test-key", server.url("/").toString()).use {
                onView(withText("Sign in")).perform(click())
                onView(withText("Continue as Ana")).perform(click())
                onView(withText("Favourites")).perform(scrollTo(), click())
                val hers = sendReport(server, "A favourite of mine has closed")
                assertEquals("Favourites", field(hers, "screenName"))
                assertEquals("member-1042", field(hers, "userId"))
                assertEquals("ana@example.test", field(hers, "email"))

                waitUntilShown(withText("Sign out"), 10_000)
                onView(withText("Sign out")).perform(click())
                val nobodys = sendReport(server, "The list is long")
                assertEquals("Nearby", field(nobodys, "screenName"))
                assertNull(field(nobodys, "userId"))
                assertNull(field(nobodys, "email"))
                waitUntilShown(withText("Sign in"), 10_000)
            }
        } finally {
            server.shutdown()
        }
    }

    /** Directions are an activity of their own, which names its screen as it is created. */
    @Test
    fun aReportFromAnActivityOfItsOwnHasTheNameItGaveItself() {
        val server = startServer()
        try {
            launchApp("test-key", server.url("/").toString()).use {
                onView(withText("Kiln Coffee")).perform(click())
                onView(withText("Directions")).perform(click())
                waitUntilShown(withText("To Kiln Coffee"), 10_000)
                val body = sendReport(server, "The way is wrong")
                assertEquals("Directions", field(body, "screenName"))
                assertEquals(listOf("Cafe", "Directions"), trail(body).takeLast(2))

                waitUntilShown(withText("Back to Kiln Coffee"), 10_000)
                onView(withText("Back to Kiln Coffee")).perform(click())
                waitUntilShown(withText("Back to Nearby"), 10_000)
            }
        } finally {
            server.shutdown()
        }
    }

    // What the example itself sets, and not what the library's own e2e tests set: its
    // environment, the screen it named, no user and no metadata.
    // check: android <run>-example <sdk version> environment=development userId=- meta.e2eRun=- screenName=Nearby appVersion=1.0 appBuild=1
    @Test
    fun aReportSentFromTheAppReachesARealBackend() {
        val args = InstrumentationRegistry.getArguments()
        val endpoint = args.getString("catchE2eEndpoint").orEmpty()
        val key = args.getString("catchE2eKey").orEmpty()
        assumeTrue("no backend given (catchE2eEndpoint, catchE2eKey)", endpoint.isNotEmpty() && key.isNotEmpty())
        val run = (args.getString("catchE2eRun")?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()) + "-example"

        launchApp(key, endpoint).use {
            onView(withText("Send feedback")).perform(click())
            waitUntilShown(tagged("catchdev.reporter.message"), 30_000)
            tag("catchdev.reporter.attachment.edit.0").perform(scrollTo()).check(matches(isDisplayed()))
            tag("catchdev.reporter.message")
                .perform(scrollTo(), click(), typeText("SDK e2e $run: a report from the example app"))
            tag("catchdev.reporter.send").perform(click())
            waitUntilShown(withText("Report sent"), 90_000)

            tag("catchdev.reporter.success.done").perform(click())
            waitUntilShown(withText("Kiln Coffee"), 10_000)
        }
    }

    /**
     * What the library's manifest adds to an app that has it. The example asks for no permission
     * of its own, so the platform permissions it ends up with are the library's.
     */
    @Test
    fun theLibraryAddsTwoPermissionsAndNoScreenAnotherAppCanOpen() {
        @Suppress("DEPRECATION") // the flags overload: the other one starts at API 33
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES,
        )
        assertEquals(
            setOf(Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE),
            info.requestedPermissions.orEmpty().filter { it.startsWith("android.permission.") }.toSet(),
        )
        for (screen in listOf("dev.catchdev.ReporterActivity", "dev.catchdev.AnnotateActivity")) {
            val activity = info.activities.orEmpty().single { it.name == screen }
            assertFalse("$screen can be opened by another app", activity.exported)
        }
    }

    // MARK: - Helpers

    /** A backend on the device that takes a report and the screenshot that goes with it. */
    private fun startServer(): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/v1/feedback/upload-url" ->
                        MockResponse().setBody("{\"uploadUrl\":\"${server.url("/upload/shot")}\",\"key\":\"feedback/uploads/shot.jpg\"}")
                    "/upload/shot" -> MockResponse()
                    "/api/v1/feedback/report" -> MockResponse().setBody("{\"id\":\"fb_example\",\"attachments\":1}")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        server.start()
        return server
    }

    /**
     * Open the reporter from the screen that shows, type [message], Send, and close the reporter
     * again. Returns the report as the server got it.
     */
    private fun sendReport(server: MockWebServer, message: String): String {
        onView(withText("Send feedback")).perform(click())
        waitUntilShown(tagged("catchdev.reporter.message"), 30_000)
        tag("catchdev.reporter.message").perform(scrollTo(), click(), typeText(message))
        tag("catchdev.reporter.send").perform(click())
        waitUntilShown(withText("Report sent"), 60_000)
        tag("catchdev.reporter.success.done").perform(click())
        val report = generateSequence { server.takeRequest(5, TimeUnit.SECONDS) }
            .first { it.path == "/api/v1/feedback/report" }
        return report.body.readUtf8()
    }

    /** The screens a report says the user was on, the one it was sent from last. */
    private fun trail(body: String): List<String> {
        val breadcrumbs = JSONObject(field(body, "meta")!!).getJSONArray("catchdev.breadcrumbs")
        return List(breadcrumbs.length()) { breadcrumbs.getJSONObject(it).getString("screen") }
    }

    /** The app's launch, told which backend to use the way a shell would tell it. */
    private fun launchApp(apiKey: String, endpoint: String): ActivityScenario<MainActivity> =
        ActivityScenario.launch(
            Intent(context, MainActivity::class.java).putExtra("apiKey", apiKey).putExtra("endpoint", endpoint),
        )

    /** One text field of a multipart report, or null when the report has no such field. */
    private fun field(body: String, name: String): String? {
        val marker = "name=\"$name\"\r\n\r\n"
        if (!body.contains(marker)) return null
        return body.substringAfter(marker).substringBefore("\r\n")
    }

    private fun tagged(value: String): Matcher<View> = withTagValue(equalTo(value as Any))

    private fun tag(value: String) = onView(tagged(value))

    /**
     * Look until the view is shown. A look that is going to be repeated fails quietly: Espresso
     * otherwise writes the view hierarchy and a screenshot to the device for every failure,
     * which takes seconds each. The last one fails the way Espresso does, with all of that.
     */
    private fun waitUntilShown(matcher: Matcher<View>, timeoutMs: Long) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                onView(matcher).withFailureHandler(FailureHandler { error, _ -> throw error }).check(matches(isDisplayed()))
                return
            } catch (error: Throwable) {
                SystemClock.sleep(250)
            }
        }
        onView(matcher).check(matches(isDisplayed()))
    }
}
