package dev.catch.catchdev

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View

/** Captures the current foreground window via PixelCopy (handles hardware-accelerated content). */
internal object ScreenshotCapturer {
    fun capture(activity: Activity, callback: (Bitmap?) -> Unit) {
        val decor: View? = activity.window?.decorView
        val width = decor?.width ?: 0
        val height = decor?.height ?: 0
        if (decor == null || width <= 0 || height <= 0) {
            callback(null)
            return
        }

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(
                activity.window,
                bitmap,
                { result -> callback(if (result == PixelCopy.SUCCESS) bitmap else null) },
                Handler(Looper.getMainLooper()),
            )
        } catch (e: Exception) {
            // FLAG_SECURE windows / illegal state → fall back to a text-only report.
            callback(null)
        }
    }
}
