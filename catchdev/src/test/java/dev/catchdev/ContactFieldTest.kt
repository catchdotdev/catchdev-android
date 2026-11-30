package dev.catchdev

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The reporter's Contact email field (`isContactFieldEnabled`) asks for the email keyboard. Its
 * input type was the email variation without the text class, which asks a keyboard for no kind
 * of text at all, so the email keyboard, with its @, might not appear.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContactFieldTest {
    private var reporter: ActivityController<ReporterActivity>? = null

    @After
    fun tearDown() {
        runCatching { reporter?.pause()?.stop()?.destroy() }
        CatchDev.isContactFieldEnabled = false
    }

    @Test
    fun theContactFieldAsksForTheEmailKeyboard() {
        CatchDev.isContactFieldEnabled = true
        val activity = Robolectric.buildActivity(ReporterActivity::class.java).setup().also { reporter = it }.get()
        val field = activity.window.decorView.findViewWithTag<EditText>("catchdev.reporter.contact")

        assertEquals(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, field.inputType)

        // What a keyboard is told when the field takes focus: text, of the email kind, on one line.
        val told = EditorInfo()
        field.onCreateInputConnection(told)
        assertEquals("text", InputType.TYPE_CLASS_TEXT, told.inputType and InputType.TYPE_MASK_CLASS)
        assertEquals("an email address", InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, told.inputType and InputType.TYPE_MASK_VARIATION)
        assertTrue("one line", (told.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0)
    }
}
