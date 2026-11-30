package dev.catchdev

import android.app.Activity
import android.content.Context
import android.content.res.Configuration as AndroidConfiguration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * The reporter opens with a screenshot of the screen it was opened from. When none could be taken
 * (a secure screen, a capture that failed), the report goes without one, and the reporter says so
 * where the screenshot would be. It used to say nothing: the person sent a report they thought
 * showed their screen.
 *
 * Through the public entry point, as a shake opens it: a host screen is up and
 * `CatchDev.presentReporter()` captures it.
 *
 * `CatchDev` installs its activity callbacks once per process, and in this JVM an earlier test's
 * `start` may have installed them on an application that is gone. So this test clears the flag
 * that remembers, and `start` installs them on this test's own (as `ReconnectTest` does for the
 * network callback).
 */
@RunWith(RobolectricTestRunner::class)
class MissingScreenshotTest {
    private lateinit var server: MockWebServer
    private lateinit var context: Context
    private var host: ActivityController<Activity>? = null
    private var reporter: ActivityController<ReporterActivity>? = null

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        context = ApplicationProvider.getApplicationContext()
        CatchDev.stopForTesting()
        for (flag in listOf("installed", "presenting", "reporterAlive")) clearFlag(flag)
        CatchDev.start(context, "ck_test_key", "http://127.0.0.1:${server.port}")
        CatchDev.awaitOutboxIdleForTesting()
    }

    @After
    fun tearDown() {
        runCatching { reporter?.pause()?.stop()?.destroy() }
        runCatching { host?.pause()?.stop()?.destroy() }
        CatchDev.isScreenshotAttachmentEnabled = true
        CatchDev.reset()
        CatchDev.stopForTesting()
        runCatching { server.shutdown() }
    }

    /** A screen the host marked secure is never captured, and the reporter says the report has no screenshot. */
    @Test
    @Config(sdk = [33])
    fun aScreenThatCouldNotBeCapturedIsSaidSoAndTheReportGoesWithoutIt() {
        val activity = openReporterFrom(hostScreen { it.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) })

        val note = activity.window.decorView.findViewWithTag<TextView>(NOTE)
        assertNotNull("the reporter says there is no screenshot", note)
        assertEquals("The screen couldn’t be captured, so no screenshot is attached.", note.text.toString())
        assertEquals(View.VISIBLE, note.visibility)
        assertNull("and there is none", activity.window.decorView.findViewWithTag<View>("catchdev.reporter.attachment.0"))

        server.enqueue(MockResponse().setBody("{\"id\":\"fb_no_screenshot\"}"))
        activity.window.decorView.findViewWithTag<EditText>("catchdev.reporter.message").setText("Sent from a secure screen")
        activity.window.decorView.findViewWithTag<View>("catchdev.reporter.send").performClick()
        awaitTag(activity, "catchdev.reporter.success.done")
        val sent = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("no upload was asked for", "/api/v1/feedback/report", sent.path)
        assertFalse(sent.body.readUtf8().contains("name=\"attachments\""))
    }

    /** A capture that fails (here a host view that throws while it is drawn, on Android 7.1) is said so too. */
    @Test
    @Config(sdk = [25])
    fun aCaptureThatFailedIsSaidSoToo() {
        var view: ExplodingView? = null
        val screen = hostScreen { activity -> activity.setContentView(ExplodingView(activity).also { view = it }) }
        view!!.armed = true

        val activity = openReporterFrom(screen)
        view!!.armed = false

        assertNotNull(activity.window.decorView.findViewWithTag<View>(NOTE))
        assertNull(activity.window.decorView.findViewWithTag<View>("catchdev.reporter.attachment.0"))
    }

    @Test
    @Config(sdk = [25])
    fun aScreenshotThatWasTakenNeedsNoNote() {
        val activity = openReporterFrom(hostScreen {})

        assertNotNull("the screenshot is attached", activity.window.decorView.findViewWithTag<View>("catchdev.reporter.attachment.0"))
        assertNull(activity.window.decorView.findViewWithTag<View>(NOTE))
    }

    /**
     * A capture that worked but can't be encoded leaves the report without a screenshot too. A
     * bitmap wider than JPEG allows (65,500 pixels) is one the encoder refuses, here as on a device.
     */
    @Test
    @Config(sdk = [33])
    fun aScreenshotThatCannotBeEncodedIsSaidSoToo() {
        CatchDev.setPendingScreenshotForTesting(Bitmap.createBitmap(70_000, 1, Bitmap.Config.ARGB_8888))

        val activity = Robolectric.buildActivity(ReporterActivity::class.java).setup().also { reporter = it }.get()

        assertNotNull(activity.window.decorView.findViewWithTag<View>(NOTE))
        assertNull(activity.window.decorView.findViewWithTag<View>("catchdev.reporter.attachment.0"))
    }

    /** The reporter handles a rotation itself (`android:configChanges`), so the note stays. */
    @Test
    @Config(sdk = [33])
    fun theNoteStaysWhenTheScreenTurns() {
        val activity = openReporterFrom(hostScreen { it.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) })
        assertNotNull(activity.window.decorView.findViewWithTag<View>(NOTE))

        val landscape = AndroidConfiguration(activity.resources.configuration).apply {
            orientation = AndroidConfiguration.ORIENTATION_LANDSCAPE
            screenWidthDp = 800
            screenHeightDp = 400
        }
        reporter!!.configurationChange(landscape)

        assertSame("the same screen, not a new one", activity, reporter!!.get())
        assertNotNull("and the note is still there", activity.window.decorView.findViewWithTag<View>(NOTE))
    }

    /** With screenshots turned off none is expected, so there is nothing to say. */
    @Test
    @Config(sdk = [33])
    fun withScreenshotsTurnedOffThereIsNothingToSay() {
        CatchDev.isScreenshotAttachmentEnabled = false

        val activity = openReporterFrom(hostScreen {})

        assertNull(activity.window.decorView.findViewWithTag<View>(NOTE))
        assertNull(activity.window.decorView.findViewWithTag<View>("catchdev.reporter.attachment.0"))
    }

    // MARK: - Helpers

    /** A host app's screen, laid out and in the foreground, set up by [configure] first. */
    private fun hostScreen(configure: (Activity) -> Unit): Activity {
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        configure(controller.get())
        controller.start().postCreate(null).resume().visible()
        host = controller
        idle() // lay it out
        return controller.get()
    }

    /** `presentReporter()` from [screen], then the reporter screen it opens. */
    private fun openReporterFrom(screen: Activity): ReporterActivity {
        CatchDev.presentReporter()
        idle() // the capture and the launch run on the main thread
        val launched = shadowOf(screen).nextStartedActivity ?: throw AssertionError("presentReporter() opened nothing")
        assertEquals(ReporterActivity::class.java.name, launched.component?.className)
        return Robolectric.buildActivity(ReporterActivity::class.java, launched).setup().also { reporter = it }.get()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitTag(activity: Activity, tag: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (activity.window.decorView.findViewWithTag<View>(tag)?.visibility == View.VISIBLE) return
            Thread.sleep(25)
        }
        throw AssertionError("$tag never showed")
    }

    private fun clearFlag(name: String) {
        CatchDev::class.java.getDeclaredField(name).apply { isAccessible = true }.setBoolean(null, false)
    }

    /** Draws normally until armed, then throws: only the capture fails, not the host's own drawing. */
    private class ExplodingView(context: Context) : View(context) {
        var armed = false

        override fun draw(canvas: Canvas) {
            check(!armed) { "draw failed" }
            super.draw(canvas)
        }
    }

    private companion object {
        const val NOTE = "catchdev.reporter.screenshot.missing"
    }
}
