package dev.catchdev

import android.os.Build
import android.view.View
import android.view.inspector.WindowInspector

/**
 * The windows this app has on screen besides its activity's: dialogs, bottom sheets, menus and
 * other pop-ups. Each is a window of its own, so a copy of the activity's window shows the page
 * under them and not what the person was looking at.
 */
internal object AppWindows {
    /**
     * The root view of every window this process has, in the order they were added, or null when
     * they can't be listed.
     *
     * - **API 29+:** `WindowInspector.getGlobalWindowViews()`, a public API.
     * - **API 24–28:** the same list read from `WindowManagerGlobal`, which has no public way in
     *   there. Those versions don't restrict the field. If a device's build has it under another
     *   name, the answer is null and the screenshot is of the activity's window alone, as it was
     *   before 0.2.4.
     */
    fun roots(): List<View>? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WindowInspector.getGlobalWindowViews() else legacyRoots()
        } catch (error: Throwable) {
            CatchDev.log("the app's windows can't be listed (${error.javaClass.simpleName}); the screenshot is of the activity alone")
            null
        }

    @Suppress("PrivateApi")
    private fun legacyRoots(): List<View>? {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null) ?: return null
        val field = global.getDeclaredField("mViews").apply { isAccessible = true }
        return when (val views = field.get(instance)) {
            is List<*> -> views.toTypedArray().filterIsInstance<View>()
            is Array<*> -> views.filterIsInstance<View>()
            else -> null
        }
    }

    /**
     * The windows showing over [decor], bottom first: those added after it that are on screen now.
     * A window of an activity that is stopped (one further down the back stack, with a dialog of
     * its own) is not visible, and is left out.
     */
    fun over(decor: View): List<View> {
        val all = roots() ?: return emptyList()
        val at = all.indexOf(decor)
        if (at < 0) return emptyList()
        return all.drop(at + 1).filter {
            it.isAttachedToWindow && it.windowVisibility == View.VISIBLE && it.visibility == View.VISIBLE &&
                it.width > 0 && it.height > 0
        }
    }
}
