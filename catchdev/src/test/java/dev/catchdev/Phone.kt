package dev.catchdev

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.rules.ExternalResource
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass

/**
 * A phone with an app on it that uses the SDK. It opens the app's activities, goes back, turns
 * round, and sends reports through the reporter. Each activity hears of it in the order Android 9
 * and later tell them, which is what a screen's name depends on. (Before that, an activity that was
 * stopped is given a result or a new intent first, and started next.)
 *
 * The app has not started the SDK until the test calls [startSdk].
 *
 * The window of the activity in front has the focus, as on a phone, from just after it resumes;
 * a window behind another, or of an activity that pauses, loses it first. (Robolectric gives no
 * window the focus by itself, and the "Shake to Report" hint waits for it.)
 */
class Phone : ExternalResource() {
    /** Where a report says it was sent from: its screen, and the trail of screens, oldest first. */
    data class Report(val screen: String?, val trail: List<String>) {
        /** The trace the report names. Not compared: a test of screens compares the screens alone. */
        var traceId: String? = null
            internal set

        /** The trace of each visit in [trail]. Not compared either. */
        var trailTraces: List<String?> = emptyList()
            internal set
    }

    private class Opened(val controller: ActivityController<out HostActivity>, val translucent: Boolean)

    /** The backend the app's SDK sends to. It answers what a test queues, or what a test's dispatcher says. */
    lateinit var server: MockWebServer
        private set

    /** The activities of the app that are open, the one in front last. */
    private val opened = ArrayDeque<Opened>()

    private val front get() = opened.last().controller

    /** The reporter that [report] has open. Android can make it again meanwhile. */
    private var openReporter: ActivityController<ReporterActivity>? = null

    override fun before() {
        server = MockWebServer().apply { start() }
        // What the test before left under way on the hint's threads is over before this one starts:
        // run on into this test, it asked this test's backend.
        CatchDev.shakeHint.awaitIdleForTesting()
        CatchDev.stopForTesting()
        // `CatchDev` hooks into its application once per process, and in this JVM an earlier test's
        // `start` may have hooked it into one that is gone.
        for (flag in listOf("installed", "presenting", "reporterAlive")) {
            CatchDev::class.java.getDeclaredField(flag).apply { isAccessible = true }.setBoolean(null, false)
        }
        CatchDev.isScreenshotAttachmentEnabled = false // not what this is for, and slow
    }

    override fun after() {
        while (opened.isNotEmpty()) runCatching { opened.removeLast().controller.pause().stop().destroy() }
        CatchDev.isScreenshotAttachmentEnabled = true
        CatchDev.isAutomaticBreadcrumbsEnabled = true
        CatchDev.reset()
        CatchDev.stopForTesting()
        CatchDev.shakeHint.awaitIdleForTesting()
        runCatching { server.shutdown() }
    }

    fun startSdk(from: Context = ApplicationProvider.getApplicationContext(), key: String = "ck_test_key") =
        CatchDev.start(from, key, "http://127.0.0.1:${server.port}")

    /**
     * Open an activity over the one in front, if there is one. [inOnCreate] is the rest of its
     * `onCreate`, after `super.onCreate()`, and [aboveSuper] what comes before that. A
     * [translucent] one lets the activity below show through, so Android doesn't stop that. When
     * it is opened [inPlace], the one in front closes itself as it opens it.
     */
    fun <T : HostActivity> open(
        type: KClass<T>,
        translucent: Boolean = false,
        inPlace: Boolean = false,
        aboveSuper: Activity.() -> Unit = {},
        inOnCreate: Activity.() -> Unit = {},
    ): T {
        val below = opened.lastOrNull()?.controller
        if (inPlace) opened.removeLast().controller.get().finish()
        below?.windowFocusChanged(false)?.pause()
        val controller = Robolectric.buildActivity(type.java)
        HostActivity.writeNextOnCreate(aboveSuper, inOnCreate)
        controller.create()
        if (controller.get().isFinishing) return controller.destroy().get() // finished in onCreate: never shown
        opened.addLast(Opened(controller, translucent))
        controller.start().postCreate(null).resume().visible().windowFocusChanged(true)
        if (inPlace) {
            if (translucent) opened[opened.size - 2].controller.restart() // shows again, behind it
            below?.stop()?.destroy()
        } else if (!translucent) {
            below?.stop()?.saveInstanceState(Bundle())
        }
        return controller.get()
    }

    /**
     * Close the activity in front. [beforePause] runs once it is finishing and still shows, and
     * [beforeResume] where the one below gets a result: before it is back.
     */
    fun back(beforePause: () -> Unit = {}, beforeResume: () -> Unit = {}) {
        val leaving = opened.removeLast()
        leaving.controller.get().finish()
        beforePause()
        leaving.controller.windowFocusChanged(false).pause()
        if (!leaving.translucent) front.restart()
        beforeResume()
        front.resume().windowFocusChanged(true)
        leaving.controller.stop().destroy()
    }

    /** Bring an activity that is open below to the front. [beforeResume] is its `onNewIntent`. */
    fun switchTo(activity: Activity, beforeResume: () -> Unit = {}) {
        val leaving = opened.last()
        val coming = opened.single { it.controller.get() === activity }
        opened.remove(coming)
        opened.addLast(coming)
        leaving.controller.windowFocusChanged(false).pause()
        if (!leaving.translucent) coming.controller.restart()
        beforeResume()
        coming.controller.resume().windowFocusChanged(true)
        leaving.controller.stop().saveInstanceState(Bundle())
    }

    /** The Home button, then the app again. [meanwhile] runs while the app is in the background. */
    fun goHomeAndComeBack(meanwhile: () -> Unit = {}) {
        front.windowFocusChanged(false).pause().stop().saveInstanceState(Bundle())
        meanwhile()
        front.restart().resume().windowFocusChanged(true)
    }

    /**
     * Turn the phone: Android replaces the activity in front with a new one, and then the one
     * below it if that shows through. [inOnCreate] is the new one's.
     */
    fun rotate(inOnCreate: Activity.() -> Unit = {}): Activity {
        val (above, below) = opened.last() to opened.getOrNull(opened.size - 2)
        HostActivity.writeNextOnCreate({}, inOnCreate)
        above.controller.recreate()
        if (above.translucent) below?.controller?.recreate()
        above.controller.windowFocusChanged(true)
        return above.controller.get()
    }

    /**
     * Android needs the memory and closes the activity in front while the app is in the
     * background. When the user returns, it makes the activity again, from the state it saved.
     * [meanwhile] runs while there is none.
     */
    fun loseTheActivityAndComeBack(meanwhile: () -> Unit) {
        val old = opened.removeLast().controller
        val state = Bundle()
        old.pause().stop().saveInstanceState(state).destroy()
        meanwhile()
        val new = Robolectric.buildActivity(old.get().javaClass)
        opened.addLast(Opened(new, translucent = false))
        new.create(state).start().restoreInstanceState(state).postCreate(state).resume().visible().windowFocusChanged(true)
    }

    /** The same with the app's whole process: a new one starts the SDK again. */
    fun loseTheProcessAndComeBack() = loseTheActivityAndComeBack {
        CatchDev.stopForTesting()
        startSdk()
    }

    /**
     * Open the reporter from the activity in front, send a report, go back to the activity, and
     * return what the backend was sent. [whileOpen] runs with the reporter on the screen.
     */
    fun report(whileOpen: () -> Unit = {}): Report {
        server.enqueue(MockResponse().setBody("{\"id\":\"fb_1\"}"))
        val host = front
        CatchDev.presentReporter()
        idle()
        val launch = shadowOf(host.get()).nextStartedActivity ?: throw AssertionError("the reporter didn't open")
        openReporter = Robolectric.buildActivity(ReporterActivity::class.java, launch)
        host.windowFocusChanged(false).pause()
        openReporter!!.setup()
        host.stop().saveInstanceState(Bundle())
        whileOpen()
        val reporter = openReporter!! // the one Android made again, if it did
        openReporter = null

        val window = reporter.get().window.decorView
        window.findViewWithTag<EditText>("catchdev.reporter.message").setText("From here")
        window.findViewWithTag<View>("catchdev.reporter.send").performClick()
        waitFor("the report to be sent") {
            window.findViewWithTag<View>("catchdev.reporter.success.done")?.visibility == View.VISIBLE
        }
        window.findViewWithTag<View>("catchdev.reporter.success.done").performClick()
        reporter.pause()
        host.restart().resume().windowFocusChanged(true)
        reporter.stop().destroy()

        val body = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
        val crumbs = JSONObject(field(body, "meta")!!).optJSONArray("catchdev.breadcrumbs")
        val visits = List(crumbs?.length() ?: 0) { crumbs!!.getJSONObject(it) }
        return Report(
            screen = field(body, "screenName"),
            trail = visits.map { it.getString("screen") },
        ).apply {
            traceId = field(body, "traceId")
            trailTraces = visits.map { if (it.has("traceId")) it.getString("traceId") else null }
        }
    }

    /**
     * In [report]'s `whileOpen`: Android makes the reporter again in the same process, from the
     * state it saved, as it does with Don't keep activities on, or after a configuration change
     * the reporter doesn't handle itself. (It handles a rotation: that keeps the same reporter.)
     */
    fun rebuildTheReporter() {
        checkNotNull(openReporter) { "no reporter is open" }.recreate()
    }

    /**
     * In [report]'s `whileOpen`: the user leaves the app with the reporter open, and the reporter
     * saves its state. [beforeItEnds] runs then, in the background, and Android ends the app's
     * process. When the user comes back, a new process starts the SDK, and Android makes the
     * reporter again, from the state it saved.
     */
    fun loseTheProcessUnderTheReporter(beforeItEnds: () -> Unit = {}) {
        val old = checkNotNull(openReporter) { "no reporter is open" }
        val state = Bundle()
        old.pause().stop().saveInstanceState(state)
        beforeItEnds()
        old.destroy()
        CatchDev.stopForTesting()
        startSdk()
        openReporter = Robolectric.buildActivity(ReporterActivity::class.java, old.get().intent).setup(state)
    }

    /**
     * Open the reporter from the activity in front and close it again with nothing sent.
     * [whileOpen] runs with the reporter on the screen, and is given it.
     */
    fun openTheReporterAndCancel(whileOpen: (Activity) -> Unit) {
        val host = front
        CatchDev.presentReporter()
        idle()
        val launch = shadowOf(host.get()).nextStartedActivity ?: throw AssertionError("the reporter didn't open")
        val reporter = Robolectric.buildActivity(ReporterActivity::class.java, launch)
        host.windowFocusChanged(false).pause()
        reporter.setup()
        host.stop().saveInstanceState(Bundle())
        whileOpen(reporter.get())
        reporter.get().finish()
        reporter.pause()
        host.restart().resume().windowFocusChanged(true)
        reporter.stop().destroy()
    }

    /** One text field of a multipart report, or null when it has no such field. */
    private fun field(body: String, name: String): String? {
        val marker = "name=\"$name\"\r\n\r\n"
        if (!body.contains(marker)) return null
        return body.substringAfter(marker).substringBefore("\r\n")
    }

    private fun waitFor(what: String, happened: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (happened()) return
            Thread.sleep(10)
        }
        throw AssertionError("waited in vain for $what")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}

/** An activity of the app's. What its `onCreate` does is written by the test that opens it. */
abstract class HostActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val (aboveSuper, inOnCreate) = written
        writeNextOnCreate({}, {})
        title = applicationInfo.loadLabel(packageManager) // the default in an app; Robolectric's is the class's full name
        aboveSuper()
        super.onCreate(savedInstanceState)
        inOnCreate()
    }

    companion object {
        private var written: Pair<Activity.() -> Unit, Activity.() -> Unit> = Pair({}, {})

        fun writeNextOnCreate(aboveSuper: Activity.() -> Unit, inOnCreate: Activity.() -> Unit) {
            written = Pair(aboveSuper, inOnCreate)
        }
    }
}
