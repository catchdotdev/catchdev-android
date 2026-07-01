package dev.catchdev

import android.content.Context
import android.os.Build
import java.util.Locale
import java.util.TimeZone

/** Best-effort device / app context collected at submit time. */
internal object DeviceContext {
    const val PLATFORM = "android"

    fun appVersion(context: Context): String? = packageInfo(context)?.versionName

    fun appBuild(context: Context): String? {
        val info = packageInfo(context) ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toString()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toString()
        }
    }

    val osVersion: String
        get() = Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString()

    /** e.g. "Google Pixel 8". */
    val device: String
        get() = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { !it.isNullOrBlank() }
            .joinToString(" ")

    val locale: String
        get() = Locale.getDefault().toLanguageTag()

    /** IANA timezone identifier, e.g. "America/New_York". */
    val timezone: String
        get() = TimeZone.getDefault().id

    private fun packageInfo(context: Context) =
        try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (e: Exception) {
            null
        }
}
