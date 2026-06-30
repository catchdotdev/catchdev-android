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
    fun now(): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        formatter.timeZone = TimeZone.getTimeZone("UTC")
        return formatter.format(Date())
    }
}
