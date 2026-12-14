package dev.catchdev

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.StrictMode
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import java.util.concurrent.Executor

/**
 * A host app's screen for the hint's tests (ShakeHintOnDeviceTest): one solid colour, with a text
 * field at the top that has the focus, and drawn under the system bars when the test asks
 * ([EXTRA_EDGE_TO_EDGE]), as apps that target Android 15 are. Lives in the androidTest sources only.
 */
open class HintHostActivity : Activity() {
    lateinit var field: EditText
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra(EXTRA_EDGE_TO_EDGE, false) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        val root = FrameLayout(this)
        root.setBackgroundColor(CaptureHostActivity.HOST_COLOR)
        field = EditText(this).apply {
            hint = "Search cafés"
            tag = FIELD
        }
        root.addView(
            field,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP),
        )
        setContentView(root)
        field.requestFocus()
    }

    companion object {
        const val EXTRA_EDGE_TO_EDGE = "edgeToEdge"
        const val FIELD = "hint-host.search"
    }
}

/**
 * The same screen in an app that gives the hint words of its own, as an app's `strings.xml` does:
 * the README's example ([WORDS]).
 */
class ReadmeWordsHostActivity : HintHostActivity() {
    @Suppress("DEPRECATION")
    override fun getResources(): android.content.res.Resources {
        val real = super.getResources()
        return object : android.content.res.Resources(real.assets, real.displayMetrics, real.configuration) {
            override fun getText(id: Int): CharSequence = if (id == R.string.catchdev_shake_hint) WORDS else super.getText(id)
        }
    }

    companion object {
        /** The README's example of words of an app's own: keep the two the same. */
        const val WORDS = "Shake for help"
    }
}

/** The same screen shown as a dialog: a small window that floats over the app (its theme, in the manifest). */
class HintDialogActivity : HintHostActivity()

/**
 * Has StrictMode tell [seen] of everything slow the calling thread does. In an object of its own:
 * `penaltyListener` is Android 9's, and Android 7 refuses to load a test class that names it.
 */
object StrictThread {
    fun listen(executor: Executor, seen: MutableList<Throwable>) {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder().detectAll().penaltyListener(executor) { seen += it }.build(),
        )
    }
}

/**
 * A host app's screen with a bottom navigation bar of three tabs, above the system's navigation
 * bar, as most apps have one: the hint's corner is over its last tab. Each tab counts its clicks.
 * Test APK only.
 */
class BottomBarHostActivity : Activity() {
    lateinit var tabs: List<android.widget.Button>
        private set

    /** Clicks on each tab, in order. Main thread. */
    val clicks = IntArray(3)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            fitsSystemWindows = true // the bar sits above the system's navigation bar, also edge to edge
            setBackgroundColor(CaptureHostActivity.HOST_COLOR)
        }
        root.addView(FrameLayout(this), android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val bar = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        tabs = listOf("Cafés", "Map", "Favourites").mapIndexed { index, name ->
            android.widget.Button(this).apply {
                text = name
                tag = "$TAB$index"
                setOnClickListener { clicks[index]++ }
            }
        }
        for (tab in tabs) bar.addView(tab, android.widget.LinearLayout.LayoutParams(0, (56 * density).toInt(), 1f))
        root.addView(bar, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
    }

    companion object {
        const val TAB = "bottom-bar.tab."
    }
}

/**
 * A host app's screen that shows a dialog as it first resumes, as an app asks for consent or a
 * rating: the dialog's window has the focus, and the screen's has not. Test APK only.
 */
class DialogOnResumeHostActivity : HintHostActivity() {
    var dialog: android.app.Dialog? = null
        private set

    override fun onResume() {
        super.onResume()
        if (dialog != null) return
        dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Rate CafeFinder")
            .setMessage("Enjoying it?")
            .setPositiveButton("Later", null)
            .show()
    }
}
