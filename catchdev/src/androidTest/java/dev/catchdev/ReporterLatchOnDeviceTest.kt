package dev.catchdev

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One reporter at a time, on a device, where Android takes its time to create an activity that was
 * started: a request for the reporter holds a latch from the call until its reporter has closed.
 */
@RunWith(AndroidJUnit4::class)
class ReporterLatchOnDeviceTest {
    @get:Rule
    val whatHadTheFocus = WhatHadTheFocus()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app = context.applicationContext as Application
    private val reporters = CopyOnWriteArrayList<Activity>()
    private lateinit var server: MockWebServer

    private val watcher = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            if (activity is ReporterActivity) reporters += activity
        }
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        CatchDev.isShakeHintEnabled = false
        CatchDev.start(context, "test-key", server.url("/").toString())
        app.registerActivityLifecycleCallbacks(watcher)
    }

    @After
    fun tearDown() {
        app.unregisterActivityLifecycleCallbacks(watcher)
        closeTheReporters()
        CatchDev.isShakeHintEnabled = true
        runCatching { server.shutdown() }
    }

    /**
     * A reporter is opened and closed. Just under eight seconds after it was asked for, another is
     * asked for, and asked for again a moment after those eight seconds (a second shake). The
     * first request's watchdog, due at eight seconds, used to free the latch the second request
     * held while Android was still creating its reporter, and two opened, one over the other.
     */
    @Test
    fun aSecondShakeDoesNotOpenAReporterOverTheOneOnItsWay() {
        for (before in listOf(60L, 30L, 10L)) {
            ActivityScenario.launch(CaptureHostActivity::class.java).use {
                reporters.clear()
                val asked = SystemClock.uptimeMillis()
                CatchDev.presentReporter()
                await("the first reporter") { reporters.size == 1 }
                SystemClock.sleep(500)
                closeTheReporters()
                reporters.clear()

                SystemClock.sleep((asked + 8_000 - before - SystemClock.uptimeMillis()).coerceAtLeast(0))
                CatchDev.presentReporter() // the next reporter, on its way
                SystemClock.sleep((asked + 8_020 - SystemClock.uptimeMillis()).coerceAtLeast(0))
                CatchDev.presentReporter() // a second shake
                await("the next reporter") { reporters.isNotEmpty() }
                SystemClock.sleep(2_000)

                assertEquals("reporters open, asked for $before ms before the earlier request's eight seconds were up", 1, reporters.size)
                closeTheReporters()
            }
        }
    }

    private fun closeTheReporters() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { reporters.forEach { it.finish() } }
        await("the reporters to close") { reporters.all { it.isDestroyed } }
    }

    private fun await(what: String, withinMs: Long = 15_000, done: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + withinMs
        while (!done()) {
            if (SystemClock.uptimeMillis() > deadline) throw AssertionError("waited $withinMs ms for $what")
            SystemClock.sleep(20)
        }
    }
}
