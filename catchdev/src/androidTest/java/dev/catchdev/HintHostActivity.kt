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
