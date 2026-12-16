package dev.catchdev.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.FailureHandler
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.catchdev.CatchDev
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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
     * Every test starts with nobody signed in and no screens visited. CafeFinder keeps who is
     * signed in on the device, and the SDK keeps who it was told and the screens for as long as
     * the process runs, which is all the tests of a run.
     */
    @Before
    fun startSignedOut() {
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
        CatchDev.reset()
    }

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
                openReporter()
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

                val mint = nextOfTheReport(server)
                assertEquals("/api/v1/feedback/upload-url", mint.path)
                assertEquals("test-key", mint.getHeader("x-access-token"))
                val asked = JSONObject(mint.body.readUtf8())
                assertEquals("screenshot", asked.getString("kind"))
                assertEquals("image/jpeg", asked.getString("contentType"))

                val upload = nextOfTheReport(server)
                assertEquals("PUT", upload.method)
                assertEquals("/upload/shot", upload.path)
                assertEquals("image/jpeg", upload.getHeader("Content-Type"))
                assertNull("the upload host never sees the access key", upload.getHeader("x-access-token"))
                assertEquals(asked.getLong("size"), upload.bodySize)
                assertTrue("a screenshot of a real screen, not an empty image", upload.bodySize > 1_000)

                val report = nextOfTheReport(server)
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
                assertEquals(listOf("Nearby", "Cafe"), trail(body))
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
                // Nothing of hers is left: none of the screens she saw, and not her session.
                assertEquals(listOf("Nearby"), trail(nobodys))
                assertNotEquals(sessionId(hers), sessionId(nobodys))
                waitUntilShown(withText("Sign in"), 10_000)
            }
        } finally {
            server.shutdown()
        }
    }

    /**
     * Directions are an activity of their own, which names no screen. Its title is only the app's
     * label, so a report calls it by its class.
     */
    @Test
    fun aReportFromAnActivityThatNamesNoScreenHasItsClassName() {
        val server = startServer()
        try {
            launchApp("test-key", server.url("/").toString()).use {
                onView(withText("Kiln Coffee")).perform(click())
                onView(withText("Directions")).perform(click())
                waitUntilShown(withText("To Kiln Coffee"), 10_000)
                val body = sendReport(server, "The way is wrong")
                assertEquals("DirectionsActivity", field(body, "screenName"))
                assertEquals(listOf("Nearby", "Cafe", "DirectionsActivity"), trail(body))

                waitUntilShown(withText("Back to Kiln Coffee"), 10_000)
                onView(withText("Back to Kiln Coffee")).perform(click())
                waitUntilShown(withText("Back to Nearby"), 10_000)
            }
        } finally {
            server.shutdown()
        }
    }

    /**
     * CafeFinder says nothing about the "Shake to Report" hint, so it has it as it comes: on a
     * first launch the SDK asks the backend how the hint looks, and shows it. It is a notice: a tap
     * on it goes to CafeFinder's own view under it, and no reporter opens.
     */
    @Test
    fun onAFirstLaunchTheHintComesUpAndATapOnItOpensNoReporter() {
        val server = startServer()
        try {
            // What the SDK keeps about the hint: without it, this is a first launch.
            File(context.noBackupFilesDir, "catchdev/shake-hint.json").delete()
            launchApp("test-key", server.url("/").toString()).use { scenario ->
                val hint = withContentDescription("Shake to report")
                assertTrue("the hint came up", shownWithin(hint, 20_000))
                val middle = awaitTheHintsMiddleOnceInPlace(scenario)

                // CafeFinder's own view under the hint's middle notes each touch that reaches it.
                val reached = java.util.concurrent.atomic.AtomicInteger()
                scenario.onActivity { activity ->
                    val under = viewUnder(activity.findViewById(android.R.id.content), middle)
                    under.setOnTouchListener { _, event ->
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) reached.incrementAndGet()
                        false // only noted: the view handles it as it would
                    }
                }
                tapOnTheScreenAt(middle)
                assertEquals("the tap on the hint reached CafeFinder's view under it", 1, reached.get())
                assertFalse("a tap on the hint opened the reporter", shownWithin(tagged("catchdev.reporter.message"), 3_000))
            }

            val asked = generateSequence { server.takeRequest(1, TimeUnit.SECONDS) }.filter { it.path == CONFIG }.toList()
            assertTrue("the SDK asked for the hint's config", asked.isNotEmpty())
            for (request in asked) {
                assertEquals("GET", request.method)
                assertEquals("test-key", request.getHeader("x-access-token"))
                assertEquals(0, request.bodySize)
            }
        } finally {
            server.shutdown()
        }
    }

    // What the example itself sets, and not what the library's own e2e tests set: its
    // environment, no user and no metadata. It is sent from Directions, which names no screen, so
    // the backend has the activity's class.
    // check: android <run>-example <sdk version> environment=development userId=- meta.e2eRun=- screenName=DirectionsActivity appVersion=1.0 appBuild=1
    @Test
    fun aReportSentFromTheAppReachesARealBackend() {
        val args = InstrumentationRegistry.getArguments()
        val endpoint = args.getString("catchE2eEndpoint").orEmpty()
        val key = args.getString("catchE2eKey").orEmpty()
        assumeTrue("no backend given (catchE2eEndpoint, catchE2eKey)", endpoint.isNotEmpty() && key.isNotEmpty())
        val run = (args.getString("catchE2eRun")?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()) + "-example"

        launchApp(key, endpoint).use {
            onView(withText("Kiln Coffee")).perform(click())
            onView(withText("Directions")).perform(click())
            waitUntilShown(withText("To Kiln Coffee"), 10_000)
            openReporter()
            tag("catchdev.reporter.attachment.edit.0").perform(scrollTo()).check(matches(isDisplayed()))
            tag("catchdev.reporter.message")
                .perform(scrollTo(), click(), typeText("SDK e2e $run: a report from the example app"))
            tag("catchdev.reporter.send").perform(click())
            waitUntilShown(withText("Report sent"), 90_000)

            tag("catchdev.reporter.success.done").perform(click())
            waitUntilShown(withText("Back to Kiln Coffee"), 10_000)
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

    /**
     * A backend on the device that takes a report and the screenshot that goes with it, and says
     * how the "Shake to Report" hint looks: as it comes, and on.
     */
    private fun startServer(): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/v1/feedback/upload-url" ->
                        MockResponse().setBody("{\"uploadUrl\":\"${server.url("/upload/shot")}\",\"key\":\"feedback/uploads/shot.jpg\"}")
                    "/upload/shot" -> MockResponse()
                    "/api/v1/feedback/report" -> MockResponse().setBody("{\"id\":\"fb_example\",\"attachments\":1}")
                    CONFIG -> MockResponse().setBody("{\"shakeHint\":{\"enabled\":true}}")
                    else -> MockResponse().setResponseCode(404)
                }
        }
        server.start()
        return server
    }

    /**
     * The next request the server got that is part of sending a report. The SDK also asks for the
     * hint's config when the app comes to the front, whenever that request happens to arrive: it
     * has a test of its own.
     */
    private fun nextOfTheReport(server: MockWebServer): RecordedRequest =
        generateSequence { server.takeRequest(5, TimeUnit.SECONDS) }.first { it.path != CONFIG }

    /**
     * Open the reporter from the screen that shows, type [message], Send, and close the reporter
     * again. Returns the report as the server got it.
     */
    private fun sendReport(server: MockWebServer, message: String): String {
        openReporter()
        tag("catchdev.reporter.message").perform(scrollTo(), click(), typeText(message))
        tag("catchdev.reporter.send").perform(click())
        waitUntilShown(withText("Report sent"), 60_000)
        tag("catchdev.reporter.success.done").perform(click())
        val report = generateSequence { server.takeRequest(5, TimeUnit.SECONDS) }
            .first { it.path == "/api/v1/feedback/report" }
        return report.body.readUtf8()
    }

    /**
     * Tap Send feedback until the reporter opens. Closing a reporter isn't instant, and there is
     * one at a time: a tap while the last one is still closing opens nothing.
     */
    private fun openReporter() {
        val deadline = SystemClock.uptimeMillis() + 60_000
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                onView(withText("Send feedback")).withFailureHandler(FailureHandler { error, _ -> throw error }).perform(click())
            } catch (error: Throwable) {
                // The reporter is opening, over the button: the look below finds it.
            }
            if (shownWithin(tagged("catchdev.reporter.message"), 5_000)) return
        }
        onView(tagged("catchdev.reporter.message")).check(matches(isDisplayed()))
    }

    /** The id of the session a report was sent in. */
    private fun sessionId(body: String): String = JSONObject(field(body, "meta")!!).getString("catchdev.sessionId")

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

    /** Where on the screen the hint's middle is once it has slid into place, and it is still up. */
    private fun awaitTheHintsMiddleOnceInPlace(scenario: ActivityScenario<MainActivity>): Point {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (true) {
            var middle: Point? = null
            scenario.onActivity { activity ->
                val hint = saying(activity.window.decorView, "Shake to report") // by its words: R8 keeps no R class of the SDK's
                if (hint != null && hint.translationX == 0f && hint.isAttachedToWindow) {
                    val at = IntArray(2).also(hint::getLocationOnScreen)
                    middle = Point(at[0] + hint.width / 2, at[1] + hint.height / 2)
                }
            }
            middle?.let { return it }
            check(SystemClock.uptimeMillis() < deadline) { "the hint did not slide into place" }
            SystemClock.sleep(50)
        }
    }

    /** The view below [root] whose content description is [words]. */
    private fun saying(root: View, words: String): View? {
        if (root.contentDescription?.toString() == words) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) saying(root.getChildAt(index), words)?.let { return it }
        return null
    }

    /** The front-most visible view of the app's own, below [root], whose bounds hold [point]. */
    private fun viewUnder(root: View, point: Point): View {
        if (root is ViewGroup) {
            for (index in root.childCount - 1 downTo 0) {
                val child = root.getChildAt(index)
                if (child.visibility != View.VISIBLE) continue
                val at = IntArray(2).also(child::getLocationOnScreen)
                if (Rect(at[0], at[1], at[0] + child.width, at[1] + child.height).contains(point.x, point.y)) return viewUnder(child, point)
            }
        }
        return root
    }

    /** A finger down and up at [point], as a person's tap reaches the window in front. */
    private fun tapOnTheScreenAt(point: Point) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x.toFloat(), point.y.toFloat(), 0)
            instrumentation.sendPointerSync(event)
            event.recycle()
        }
        instrumentation.waitForIdleSync()
    }

    private companion object {
        /** Where the SDK asks how the hint looks. */
        const val CONFIG = "/api/v1/feedback/config"
    }

    private fun tag(value: String) = onView(tagged(value))

    /**
     * Look until the view is shown. A look that is going to be repeated fails quietly: Espresso
     * otherwise writes the view hierarchy and a screenshot to the device for every failure,
     * which takes seconds each. The last one fails the way Espresso does, with all of that.
     */
    private fun waitUntilShown(matcher: Matcher<View>, timeoutMs: Long) {
        if (!shownWithin(matcher, timeoutMs)) onView(matcher).check(matches(isDisplayed()))
    }

    /** Whether the view is shown within [timeoutMs], looking quietly as [waitUntilShown] does. */
    private fun shownWithin(matcher: Matcher<View>, timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                onView(matcher).withFailureHandler(FailureHandler { error, _ -> throw error }).check(matches(isDisplayed()))
                return true
            } catch (error: Throwable) {
                SystemClock.sleep(250)
            }
        }
        return false
    }
}
