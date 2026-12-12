package dev.catchdev

import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

/**
 * Leaving the reporter with something typed asks first. Until 0.2.4 one Back, or a Back swipe
 * from the edge of the screen, closed it and threw the words away.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscardingADraftTest {
    private lateinit var reporter: ActivityController<ReporterActivity>

    @Before
    fun setUp() {
        CatchDev.stopForTesting()
        CatchDev.start(ApplicationProvider.getApplicationContext(), "k", "http://127.0.0.1:1")
        ShadowAlertDialog.reset()
    }

    @After
    fun tearDown() {
        runCatching { reporter.pause().stop().destroy() }
        CatchDev.reset()
        CatchDev.stopForTesting()
    }

    @Test
    fun backWithNothingTypedClosesTheReporterAtOnce() {
        val activity = open()
        back(activity)
        assertTrue(activity.isFinishing)
        assertNull("no question was asked", ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test
    fun backWithOnlySpacesTypedClosesTheReporterAtOnce() {
        val activity = open()
        type(activity, "   \n ")
        back(activity)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun backWithWordsTypedAsksAndKeepEditingKeepsThem() {
        val activity = open()
        type(activity, "The total is wrong after I remove an item")

        back(activity)

        assertFalse("the reporter is still open", activity.isFinishing)
        val question = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(question.isShowing)
        assertEquals("Discard this report?", shadowOf(question).title)
        assertEquals("It hasn’t been sent.", shadowOf(question).message)

        question.getButton(DialogInterface.BUTTON_NEGATIVE).also { assertEquals("Keep editing", it.text) }.performClick()
        idle()
        assertFalse(activity.isFinishing)
        assertEquals("The total is wrong after I remove an item", message(activity).text.toString())
    }

    @Test
    fun discardClosesTheReporter() {
        val activity = open()
        type(activity, "Never mind")
        back(activity)

        ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE)
            .also { assertEquals("Discard", it.text) }.performClick()
        idle()
        assertTrue(activity.isFinishing)
    }

    @Test
    fun theCloseButtonAsksToo() {
        val activity = open()
        type(activity, "Half a sentence")
        activity.window.decorView.findViewWithTag<View>("catchdev.reporter.cancel").performClick()
        assertFalse(activity.isFinishing)
        assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
    }

    /** Words typed under Bug are a draft while the Feedback tab shows, and the other way round. */
    @Test
    fun wordsTypedUnderTheOtherTabAreADraftToo() {
        val activity = open()
        activity.window.decorView.findViewWithTag<View>("catchdev.reporter.tab.bug").performClick()
        type(activity, "It crashes on the second tap")
        activity.window.decorView.findViewWithTag<View>("catchdev.reporter.tab.feedback").performClick()
        assertEquals("", message(activity).text.toString())

        back(activity)
        assertFalse(activity.isFinishing)
    }

    @Test
    fun aSecondBackWhileTheQuestionIsUpAsksOnlyOnce() {
        val activity = open()
        type(activity, "Twice")
        back(activity)
        val first = ShadowAlertDialog.getLatestAlertDialog()
        back(activity)
        assertTrue(first === ShadowAlertDialog.getLatestAlertDialog())
    }

    /**
     * With predictive back (Android 13 and later) Back reaches the reporter only while it holds a
     * callback, so it holds one exactly while there is something to ask about.
     */
    @Test
    fun backIsHeldOnlyWhileThereIsADraft() {
        val activity = open()
        assertFalse("nothing typed", activity.holdsBack)
        type(activity, "A")
        assertTrue("something typed", activity.holdsBack)
        type(activity, "")
        assertFalse("deleted again", activity.holdsBack)
        type(activity, "Again")
        back(activity)
        ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue("kept editing", activity.holdsBack)
    }

    /** The reporter's palette is what its intent says: decided from the app's screen it opened over. */
    @Test
    fun theReporterIsAsDarkAsItsIntentSays() {
        val dark = Robolectric.buildActivity(
            ReporterActivity::class.java,
            Intent().putExtra(ReporterColors.EXTRA_DARK, true),
        ).setup()
        val light = Robolectric.buildActivity(
            ReporterActivity::class.java,
            Intent().putExtra(ReporterColors.EXTRA_DARK, false),
        ).setup()
        try {
            assertEquals(0xFF09090B.toInt(), rootColour(dark.get()))
            assertEquals(0xFFFFFFFF.toInt(), rootColour(light.get()))
        } finally {
            dark.pause().stop().destroy()
            light.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "night")
    fun automaticFollowsTheScreenAndTheOtherTwoDoNot() {
        val night = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(ReporterColors.darkFor(night, ReporterAppearance.AUTOMATIC))
        assertFalse(ReporterColors.darkFor(night, ReporterAppearance.LIGHT))
        assertTrue(ReporterColors.darkFor(night, ReporterAppearance.DARK))
    }

    @Test
    @Config(qualifiers = "notnight")
    fun automaticIsLightOverALightScreen() {
        val day = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(ReporterColors.darkFor(day, ReporterAppearance.AUTOMATIC))
        assertTrue(ReporterColors.darkFor(day, ReporterAppearance.DARK))
    }

    // MARK: - Helpers

    private fun open(): ReporterActivity {
        reporter = Robolectric.buildActivity(ReporterActivity::class.java).setup()
        return reporter.get()
    }

    private fun message(activity: ReporterActivity): EditText =
        activity.window.decorView.findViewWithTag("catchdev.reporter.message")

    private fun type(activity: ReporterActivity, text: String) {
        message(activity).setText(text)
        idle()
    }

    @Suppress("DEPRECATION")
    private fun back(activity: ReporterActivity) {
        activity.onBackPressed()
        idle()
    }

    private fun rootColour(activity: ReporterActivity): Int =
        (activity.window.decorView.findViewWithTag<View>("catchdev.reporter.root").background as ColorDrawable).color

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
