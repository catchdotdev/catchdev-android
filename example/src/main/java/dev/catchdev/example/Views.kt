package dev.catchdev.example

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

// The few views CafeFinder's screens are made of, built in code.

private val Activity.gap: Int get() = (16 * resources.displayMetrics.density).toInt()

internal fun Activity.column(): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, gap)
    }

/** A whole screen that scrolls, below the status bar: Android 15 and later draw an app edge to edge. */
internal fun Activity.scrolling(content: View): ScrollView =
    ScrollView(this).apply {
        setBackgroundColor(Color.WHITE)
        fitsSystemWindows = true
        addView(content)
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
