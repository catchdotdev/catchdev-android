package dev.catchdev

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager

/** Captures the current foreground window via PixelCopy (handles hardware-accelerated content). */
internal object ScreenshotCapturer {
    fun capture(activity: Activity, callback: (Bitmap?) -> Unit) {
        // Honor FLAG_SECURE: the host explicitly marked this screen as sensitive
        // (passwords, payments). An in-process PixelCopy of our own window is NOT
        // blocked by the flag (it only stops system screenshots/MediaProjection), so
        // we must check it ourselves — the docs promise secure screens are skipped.
        val flags = activity.window?.attributes?.flags ?: 0
        if (flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
            callback(null)
            return
        }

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
            // Missing/invalid backing surface (mid-teardown) → text-only report.
            callback(null)
        }
    }
}
