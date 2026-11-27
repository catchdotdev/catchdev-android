package dev.catchdev

import android.annotation.TargetApi
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.view.WindowManager

/**
 * Captures the current foreground window for the reporter.
 *
 * - **API 26+:** `PixelCopy` of the window, which includes hardware-accelerated content.
 * - **API 24–25:** the `Window` overload of `PixelCopy.request` doesn't exist there, so the
 *   root view is drawn into a `Bitmap` through a `Canvas` instead. That misses only
 *   SurfaceView/TextureView content.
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

    /** `PixelCopy.request(Window, …)` was added in API 26 (O); before that, draw the views. */
    internal fun methodFor(sdkInt: Int): Method =
        if (sdkInt >= Build.VERSION_CODES.O) Method.PIXEL_COPY else Method.DRAW_VIEW

    fun capture(activity: Activity, callback: (Bitmap?) -> Unit) =
        capture(activity, methodFor(Build.VERSION.SDK_INT), callback)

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
                when {
                    // Honor FLAG_SECURE: the host marked this screen as sensitive (passwords,
                    // payments). An in-process capture of our own window is NOT blocked by the
                    // flag (it only stops system screenshots/MediaProjection), so check it here —
                    // the docs promise secure screens are skipped.
                    window == null || window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 -> null
                    decor == null || decor.width <= 0 || decor.height <= 0 -> null
                    method == Method.PIXEL_COPY -> {
                        requestPixelCopy(window, decor, callback) // the listener delivers it
                        return
                    }
                    else -> drawViewHierarchy(decor).also { captured(Method.DRAW_VIEW) }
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

    private fun drawViewHierarchy(decor: View): Bitmap {
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bitmap))
        return bitmap
    }
}
