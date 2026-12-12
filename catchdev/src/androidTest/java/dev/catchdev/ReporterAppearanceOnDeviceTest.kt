package dev.catchdev

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.CoreMatchers.equalTo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The reporter is as dark as the app it opens over, on a device, through the public entry point.
 *
 * The reporter is an activity of the SDK's own, so Android gives it the phone's night mode. An app
 * that sets its own (as `AppCompatDelegate.setDefaultNightMode` does, for its own activities only)
 * used to get a light reporter over a dark app.
 */
@RunWith(AndroidJUnit4::class)
class ReporterAppearanceOnDeviceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        // These tests are about an app that differs from the phone, so the phone must be light.
        val phoneIsDark =
            context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        assumeFalse("the device is in dark mode", phoneIsDark)
        CatchDev.start(context, "test-key", "http://127.0.0.1:1") // nothing is sent
        CatchDev.clearOutboxForTesting()
        CatchDev.isScreenshotAttachmentEnabled = false
    }

    @After
    fun tearDown() {
        CatchDev.reporterAppearance = ReporterAppearance.AUTOMATIC
        CatchDev.isScreenshotAttachmentEnabled = true
    }

    @Test
    fun overAnAppThatSetsItsOwnDarkModeTheReporterIsDark() {
        assertEquals("reporter background", DARK_BACKGROUND, reporterBackgroundOver(NightHostActivity::class.java))
    }

    @Test
    fun overALightAppTheReporterIsLight() {
        assertEquals("reporter background", LIGHT_BACKGROUND, reporterBackgroundOver(CaptureHostActivity::class.java))
    }

    @Test
    fun anAppCanAskForADarkReporterOverAScreenAndroidCallsLight() {
        CatchDev.reporterAppearance = ReporterAppearance.DARK
        assertEquals("reporter background", DARK_BACKGROUND, reporterBackgroundOver(CaptureHostActivity::class.java))
    }

    @Test
    fun anAppCanAskForALightReporterOverADarkScreen() {
        CatchDev.reporterAppearance = ReporterAppearance.LIGHT
        assertEquals("reporter background", LIGHT_BACKGROUND, reporterBackgroundOver(NightHostActivity::class.java))
    }

    private fun <T : Activity> reporterBackgroundOver(host: Class<T>): Int {
        var background = 0
        ActivityScenario.launch(host).use {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            CatchDev.presentReporter()
            waitForTag("catchdev.reporter.message")
            tag("catchdev.reporter.root").check { view, notFound ->
                if (view == null) throw notFound
                background = (view.background as ColorDrawable).color
            }
            tag("catchdev.reporter.cancel").perform(click())
        }
        return background
    }

    private fun tag(value: String) = onView(withTagValue(equalTo(value as Any)))

    private fun waitForTag(value: String, timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                tag(value).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
                return
            } catch (_: Throwable) {
                Thread.sleep(100)
            }
        }
        tag(value).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
    }

    private companion object {
        const val LIGHT_BACKGROUND = 0xFFFFFFFF.toInt()
        const val DARK_BACKGROUND = 0xFF09090B.toInt()
    }
}
