package dev.catchdev

import android.os.Build
import android.view.View
import android.view.WindowManager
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
     *   there. Android 7 and 8 don't restrict the field; Android 9 allows it and reports it to an
     *   app that asked StrictMode for `detectNonSdkApiUsage`. If a device's build has it under
     *   another name, the answer is null and the screenshot is of the activity's window alone, as
     *   it was before 0.2.4.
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
     * The windows showing over the activity whose root view is [decor], bottom first.
     *
     * They are picked by whose they are, not by when they were added: a dialog an activity shows
     * in `onCreate`, or one a `FragmentManager` restores in `onStart`, is added before the
     * activity's own window is (that happens after `onResume`), so it comes first in the list.
     *
     * - A dialog is an application window with the activity's token.
     * - A menu or another pop-up is a sub-window: its token is the activity's window, or the
     *   dialog's, that it was opened in.
     *
     * So this is the activity's dialogs in the order they were added, each followed by its
     * pop-ups, after the activity's own pop-ups, which is how they are stacked on screen. A toast,
     * another activity's windows (one further down the back stack, or beside this one in split
     * screen) and a window on another display belong to none of these, and are left out.
     *
     * [isShowing] is a test's way in: a JVM test has no window manager to make a window visible.
     */
    fun over(decor: View, isShowing: (View) -> Boolean = ::isOnScreen): List<View> {
        val all = roots() ?: return emptyList()
        if (decor !in all) return emptyList()
        val activityToken = (decor.layoutParams as? WindowManager.LayoutParams)?.token
        val displayId = decor.display?.displayId
        val showing = all.filter { it !== decor && isShowing(it) && it.display?.displayId == displayId }

        // A pop-up's parent is an activity's window or a dialog's, never another pop-up's: one
        // opened from inside a pop-up carries the same parent, and comes after it here.
        fun popupsOf(parent: View): List<View> {
            val token = parent.windowToken ?: return emptyList()
            return showing.filter { isPopup(it) && params(it)?.token === token }
        }
        val dialogs = showing.filter { isDialog(it) && params(it)?.token === activityToken }
        return popupsOf(decor) + dialogs.flatMap { listOf(it) + popupsOf(it) }
    }

    /** `WindowManager.LayoutParams.TYPE_APPLICATION_MEDIA_OVERLAY`, which the SDK hides. */
    private const val TYPE_APPLICATION_MEDIA_OVERLAY = 1004

    /**
     * Whether any window of this app showing on [decor]'s display, drawn into the screenshot or
     * not, is marked secure. Wider than [over] on purpose: a secure window is a reason for no
     * screenshot whoever it belongs to.
     */
    fun anySecureShowing(decor: View): Boolean {
        val displayId = decor.display?.displayId
        return roots().orEmpty().any {
            it.isAttachedToWindow && it.windowVisibility == View.VISIBLE && it.display?.displayId == displayId &&
                (params(it)?.flags ?: 0) and WindowManager.LayoutParams.FLAG_SECURE != 0
        }
    }

    private fun params(root: View) = root.layoutParams as? WindowManager.LayoutParams

    private fun isDialog(root: View): Boolean {
        val type = params(root)?.type ?: return false
        return type in WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW..WindowManager.LayoutParams.LAST_APPLICATION_WINDOW
    }

    /** A sub-window drawn over its parent. A video's surface is a sub-window under it, and is not one of these. */
    private fun isPopup(root: View): Boolean {
        val type = params(root)?.type ?: return false
        return type in WindowManager.LayoutParams.FIRST_SUB_WINDOW..WindowManager.LayoutParams.LAST_SUB_WINDOW &&
            type != WindowManager.LayoutParams.TYPE_APPLICATION_MEDIA &&
            type != TYPE_APPLICATION_MEDIA_OVERLAY
    }

    /** On screen, and not made invisible with an alpha of zero. */
    private fun isOnScreen(root: View): Boolean =
        root.isAttachedToWindow && root.windowVisibility == View.VISIBLE && root.visibility == View.VISIBLE &&
            root.width > 0 && root.height > 0 && root.alpha > 0f && (params(root)?.alpha ?: 1f) > 0f
}
