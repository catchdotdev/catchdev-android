package dev.catchdev

import android.annotation.TargetApi
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Picture
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.view.WindowManager

/**
 * Captures what the app has on screen for the reporter: the activity's window, and over it every
 * dialog, bottom sheet, menu and other pop-up the app shows ([AppWindows]).
 *
 * The activity's window:
 * - **API 26+:** `PixelCopy` of the window, which includes hardware-accelerated content.
 * - **API 24–25:** the `Window` overload of `PixelCopy.request` doesn't exist there, so the
 *   root view is drawn into a `Bitmap` through a `Canvas` instead. That misses only
 *   SurfaceView/TextureView content.
 *
 * The windows over it have no `Window` the SDK can reach, so each one's views are drawn
 * ([render]), over the dimming it asks for, where it is on the screen. A video or a map in a
 * dialog (a SurfaceView or TextureView) comes out blank, and so do shadows.
 *
 * **A secure window is never captured, and neither is anything with one**: if the activity or any
 * window over it has `FLAG_SECURE`, there is no screenshot at all.
 *
 * **Capture can never crash the host.** Anything it throws, on any API level, is caught and
 * logged once, and the report goes out text-only.
 */
internal object ScreenshotCapturer {
    /** How a window is captured. */
    internal enum class Method { PIXEL_COPY, DRAW_VIEW }

    /**
     * How the last screenshot that was actually captured got taken; null until one is. Logged
     * (with debug logging on) and read by the instrumented test that proves each API level takes
     * its own path.
     */
    @Volatile
    internal var lastCaptureMethod: Method? = null

    /** How many windows over the activity's the last screenshot holds. Read by the tests. */
    @Volatile
    internal var lastCaptureWindowsOver: Int = 0

    /** `PixelCopy.request(Window, …)` was added in API 26 (O); before that, draw the views. */
    internal fun methodFor(sdkInt: Int): Method =
        if (sdkInt >= Build.VERSION_CODES.O) Method.PIXEL_COPY else Method.DRAW_VIEW

    fun capture(activity: Activity, callback: (Bitmap?) -> Unit) = capture(activity, methodNow(activity), callback)

    /**
     * [methodFor] this device, with one exception: a window whose surface may show something its
     * views no longer hold. That is the "Shake to Report" hint, taken away and the window not
     * drawn since (the app is holding its drawing back). A copy of the surface would have the
     * hint in it, so the views are drawn instead, as on Android 7. Views that only the GPU can
     * draw (a hardware bitmap) make that fail, and then there is no screenshot: better none than
     * one with the hint in it. With no hint in play, nothing is different.
     */
    private fun methodNow(activity: Activity): Method =
        if (CatchDev.shakeHint.mayStillBeOnTheSurfaceOf(activity)) Method.DRAW_VIEW else methodFor(Build.VERSION.SDK_INT)

    /**
     * [callback] fires exactly once: with the screenshot, or with null for a text-only report
     * (secure screen, no laid-out window, or a failed capture). It runs synchronously, except
     * after a successful PixelCopy request, when it runs on the main thread.
     */
    internal fun capture(activity: Activity, method: Method, callback: (Bitmap?) -> Unit) {
        val screenshot: Bitmap? =
            try {
                val window = activity.window
                val decor: View? = window?.decorView
                val over = if (decor != null) AppWindows.over(decor) else emptyList()
                when {
                    // Honor FLAG_SECURE: the host marked this screen as sensitive (passwords,
                    // payments). An in-process capture of our own window is NOT blocked by the
                    // flag (it only stops system screenshots/MediaProjection), so check it here —
                    // the docs promise secure screens are skipped.
                    window == null || window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 -> null
                    // A dialog can be secure over a screen that isn't (a PIN, a card number).
                    decor != null && (over.any { isSecure(it) } || AppWindows.anySecureShowing(decor)) -> null
                    decor == null || decor.width <= 0 || decor.height <= 0 -> null
                    method == Method.PIXEL_COPY -> {
                        // The listener delivers it.
                        requestPixelCopy(window, decor) { copied -> callback(copied?.let { drawOver(it, decor, over) }) }
                        return
                    }
                    else -> drawOver(drawViewHierarchy(decor), decor, over).also { captured(Method.DRAW_VIEW) }
                }
            } catch (error: Throwable) {
                // Throwable, not Exception: the Android 7 crash was a NoSuchMethodError, an Error.
                CatchDev.warn("screenshot capture failed (${error.javaClass.simpleName}: ${error.message}); sending the report without one")
                null
            }
        callback(screenshot)
    }

    @TargetApi(Build.VERSION_CODES.O) // called only when methodFor() picked PIXEL_COPY
    private fun requestPixelCopy(window: Window, decor: View, callback: (Bitmap?) -> Unit) {
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(
            window,
            bitmap,
            { result ->
                if (result == PixelCopy.SUCCESS) captured(Method.PIXEL_COPY) else CatchDev.log("PixelCopy failed with result $result")
                callback(if (result == PixelCopy.SUCCESS) bitmap else null)
            },
            Handler(Looper.getMainLooper()),
        )
    }

    private fun captured(method: Method) {
        lastCaptureMethod = method
        CatchDev.log("screenshot captured with ${if (method == Method.PIXEL_COPY) "PixelCopy" else "View.draw"} on API ${Build.VERSION.SDK_INT}")
    }

    private fun isSecure(root: View): Boolean {
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return false
        return params.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }

    /**
     * Draws the windows in [over] onto [base], the picture of the activity's window, bottom first,
     * and returns [base]. A window that can't be drawn is left out and logged: the screenshot then
     * shows what is under it, as every screenshot did before 0.2.4. Never throws.
     */
    internal fun drawOver(base: Bitmap, decor: View, over: List<View>): Bitmap {
        var drawn = 0
        try {
            val canvas = Canvas(base)
            val origin = IntArray(2).also { decor.getLocationOnScreen(it) }
            for (root in over) {
                try {
                    // Closed while the copy of the activity's window was on its way: it has no
                    // place on the screen any more.
                    if (!root.isAttachedToWindow) continue
                    val picture = render(root)
                    val params = root.layoutParams as? WindowManager.LayoutParams
                    if (params != null && params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0) {
                        canvas.drawColor(Color.argb((params.dimAmount.coerceIn(0f, 1f) * 255).toInt(), 0, 0, 0))
                    }
                    val at = IntArray(2).also { root.getLocationOnScreen(it) }
                    canvas.drawBitmap(picture, (at[0] - origin[0]).toFloat(), (at[1] - origin[1]).toFloat(), null)
                    picture.recycle()
                    drawn++
                } catch (error: Throwable) {
                    CatchDev.warn("a window over the screen couldn't be drawn (${error.javaClass.simpleName}: ${error.message}); the screenshot shows what is under it")
                }
            }
        } catch (error: Throwable) {
            CatchDev.warn("the windows over the screen couldn't be drawn (${error.javaClass.simpleName}: ${error.message})")
        }
        lastCaptureWindowsOver = drawn
        if (drawn > 0) CatchDev.log("screenshot includes $drawn window(s) over the screen")
        return base
    }

    /**
     * A window's views as a bitmap. From API 28 they are recorded and played back by the hardware
     * renderer, because a software canvas refuses the hardware bitmaps image loaders make. Below
     * that, and if the renderer fails, they are drawn in software.
     */
    private fun render(root: View): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                return renderRecorded(root)
            } catch (error: Throwable) {
                CatchDev.log("a recorded drawing failed (${error.javaClass.simpleName}); drawing in software")
            }
        }
        return drawViewHierarchy(root)
    }

    @TargetApi(Build.VERSION_CODES.P)
    private fun renderRecorded(root: View): Bitmap {
        val picture = Picture()
        root.draw(picture.beginRecording(root.width, root.height))
        picture.endRecording()
        val played = Bitmap.createBitmap(picture)
        if (played.config != Bitmap.Config.HARDWARE) return played
        // A hardware bitmap can't be drawn onto the screenshot's canvas: read it back.
        val copy = played.copy(Bitmap.Config.ARGB_8888, false)
        played.recycle()
        return copy ?: throw IllegalStateException("the recorded drawing couldn't be read back")
    }

    private fun drawViewHierarchy(decor: View): Bitmap {
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bitmap))
        return bitmap
    }
}
