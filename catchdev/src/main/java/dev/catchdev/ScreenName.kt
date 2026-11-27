package dev.catchdev

import android.app.Activity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Resolves a stable, human-readable screen name for the breadcrumb trail + current-screen. */
internal object ScreenName {
    fun of(activity: Activity): String {
        val title = activity.title?.toString()?.trim()
        // An activity title is often just the app label; prefer it only when it differs
        // from the application label, otherwise fall back to the class name.
        val appLabel = activity.applicationInfo.loadLabel(activity.packageManager).toString()
        if (!title.isNullOrEmpty() && title != appLabel) return title
        return activity::class.java.simpleName
    }
}

/** Single source of truth for the ISO-8601 timestamps used across the SDK. */
internal object Timestamps {
    fun now(): String = format(System.currentTimeMillis())

    fun format(epochMillis: Long): String = formatter().format(Date(epochMillis))

    /** Epoch millis of a timestamp in this format, or null if it isn't one. */
    fun parse(iso: String): Long? =
        try {
            formatter().parse(iso)?.time
        } catch (e: Exception) {
            null
        }

    // SimpleDateFormat is not thread-safe, so every call gets its own.
    private fun formatter() =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
}
