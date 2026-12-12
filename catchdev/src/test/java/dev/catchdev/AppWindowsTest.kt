package dev.catchdev

import android.app.Activity
import android.app.Dialog
import android.os.Bundle
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.PopupWindow
import android.widget.Toast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Which windows are over a screen. They are picked by whose they are: a dialog shown before its
 * activity first resumes is added before the activity's own window, and one picked by its place
 * in the list was missed, a secure one included.
 *
 * On 28 the list comes from `WindowManagerGlobal`, on 34 from `WindowInspector`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
class AppWindowsTest {
    class DialogFirst : Activity() {
        lateinit var dialog: Dialog

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(View(this))
            dialog = Dialog(this).apply {
                setContentView(View(context))
                show()
            }
        }
    }

    class Plain : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setContentView(View(this))
        }
    }

    @Test
    fun aDialogShownInOnCreateIsOverItsActivityThoughItWasAddedFirst() {
        val controller = Robolectric.buildActivity(DialogFirst::class.java).setup()
        val activity = controller.get()
        val decor = activity.window.decorView
        val dialogRoot = activity.dialog.window!!.decorView

        idle()
        val all = AppWindows.roots()!!
        assertTrue("the dialog was added before the activity's window", all.indexOf(dialogRoot) < all.indexOf(decor))
        assertEquals(listOf(dialogRoot), over(decor))
        controller.pause().stop().destroy()
    }

    @Test
    fun aDialogShownLaterIsOverItsActivityAndGoneWhenDismissed() {
        val controller = Robolectric.buildActivity(Plain::class.java).setup()
        val activity = controller.get()
        val decor = activity.window.decorView
        idle()
        assertEquals(emptyList<View>(), over(decor))

        val dialog = Dialog(activity).apply {
            setContentView(View(context))
            show()
        }
        idle()
        assertEquals(listOf(dialog.window!!.decorView), over(decor))
        dialog.dismiss()
        idle()
        assertEquals(emptyList<View>(), over(decor))
        controller.pause().stop().destroy()
    }

    /** Another activity's dialog is not over this one, whichever was made first. */
    @Test
    fun anotherActivitysDialogIsNotOverThisOne() {
        val other = Robolectric.buildActivity(DialogFirst::class.java).setup()
        val mine = Robolectric.buildActivity(Plain::class.java).setup()
        idle()
        assertEquals(emptyList<View>(), over(mine.get().window.decorView))
        assertEquals(1, over(other.get().window.decorView).size)
        mine.pause().stop().destroy()
        other.pause().stop().destroy()
    }

    /** A pop-up belongs to the window it is anchored in: it comes right after it, under a later dialog. */
    @Test
    fun aPopupComesAfterTheWindowItIsAnchoredIn() {
        val controller = Robolectric.buildActivity(Plain::class.java).setup()
        val activity = controller.get()
        val decor = activity.window.decorView
        val dialog = Dialog(activity).apply {
            setContentView(View(context))
            show()
        }
        val popupView = View(activity)
        val popup = PopupWindow(popupView, 100, 100)
        popup.showAtLocation(decor, Gravity.CENTER, 0, 0) // shown after the dialog, anchored in the activity
        idle()

        val over = over(decor)
        assertEquals(2, over.size)
        assertEquals("the activity's pop-up is under its dialog", dialog.window!!.decorView, over[1])
        popup.dismiss()
        dialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test
    fun aToastIsNotOverTheScreen() {
        val controller = Robolectric.buildActivity(Plain::class.java).setup()
        Toast.makeText(controller.get(), "Saved", Toast.LENGTH_SHORT).show()
        idle()
        assertEquals(emptyList<View>(), over(controller.get().window.decorView))
        controller.pause().stop().destroy()
    }

    /** Under Robolectric no window is ever "visible", so attached stands for on screen. */
    private fun over(decor: View) = AppWindows.over(decor) { it.isAttachedToWindow }

    /** A window is attached when the main looper turns. */
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
