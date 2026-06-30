package dev.catchdev

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

/**
 * The reporter's zinc/neutral design tokens, mirroring the `Shake Report` design's light +
 * dark palettes. Resolved once from the context's night-mode flag (mirrors the iOS dynamic
 * colors). Self-contained — no XML color resources needed.
 */
internal class ReporterColors private constructor(val dark: Boolean) {
    private fun c(light: String, dark: String): Int = Color.parseColor(if (this.dark) dark else light)

    val bg = c("#ffffff", "#09090b")
    val elevated = c("#fafafa", "#131316")
    val mutedBg = c("#f4f4f5", "#1c1c20")
    val border = c("#e4e4e7", "#27272a")
    val borderSoft = c("#f1f1f3", "#1c1c20")
    val text = c("#09090b", "#fafafa")
    val textSoft = c("#3f3f46", "#d4d4d8")
    val textMuted = c("#71717a", "#a1a1aa")
    val textFaint = c("#a1a1aa", "#71717a")
    val fieldBg = c("#fafafa", "#131316")
    val actionBg = c("#09090b", "#fafafa")
    val actionFg = c("#fafafa", "#09090b")
    val feedbackAccent = c("#6366f1", "#818cf8")
    val feedbackAccentBg = c("#eef2ff", "#1e1b4b")
    val bugAccent = c("#16a34a", "#4ade80")
    val bugAccentBg = c("#f0fdf4", "#052e16")

    fun accent(type: ReportType) = if (type == ReportType.BUG) bugAccent else feedbackAccent

    fun accentBg(type: ReportType) = if (type == ReportType.BUG) bugAccentBg else feedbackAccentBg

    /** Severity tone (foreground, tinted background). */
    fun severityTone(severity: Severity): Pair<Int, Int> =
        when (severity) {
            Severity.BLOCKS -> c("#dc2626", "#f87171") to c("#fef2f2", "#2a1416")
            Severity.ANNOYING -> c("#f97316", "#fb923c") to c("#fff7ed", "#2a1a0f")
            Severity.MINOR -> c("#eab308", "#facc15") to c("#fefce8", "#2a2410")
        }

    companion object {
        fun of(context: Context): ReporterColors {
            val dark =
                (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            return ReporterColors(dark)
        }
    }
}
