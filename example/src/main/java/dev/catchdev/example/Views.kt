package dev.catchdev.example

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.WindowCompat

// The few views CafeFinder's screens are made of, built in code.

private val Activity.gap: Int get() = (16 * resources.displayMetrics.density).toInt()

internal fun Activity.column(): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, gap)
    }

/**
 * Show [content] as the whole screen, scrolling, on white. An app that targets Android 15 or later,
 * as this one does, is drawn edge to edge there, under the status bar: the page keeps clear of it,
 * and the status bar's icons are dark, to show on the white. Before Android 15 the status bar is
 * white too.
 */
@Suppress("DEPRECATION") // statusBarColor: Android 15 and later draw no colour of their own there.
internal fun Activity.show(content: View) {
    setContentView(
        ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            fitsSystemWindows = true
            addView(content)
        },
    )
    window.statusBarColor = Color.WHITE
    WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
}

internal fun Activity.text(words: String, isTitle: Boolean = false): TextView =
    TextView(this).apply {
        text = words
        setTextColor(Color.BLACK)
        if (isTitle) {
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        }
        setPadding(gap, gap / 2, gap, gap / 2)
    }

internal fun Activity.button(label: String, onClick: () -> Unit): Button =
    Button(this).apply {
        text = label
        setAllCaps(false) // as written, for the eye and for a screen reader
        setOnClickListener { onClick() }
    }
