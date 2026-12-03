package dev.catchdev

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button

/**
 * A host app's screen that names itself where an app would ([NamedScreenTest]): in `onCreate`, and
 * when it is given another activity's result or a new intent. Its one button closes it, with the
 * result "Receipt". Lives in the androidTest sources only — never in the library.
 */
open class NamedHostActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only the first time: the one made in its place has the name without being told.
        if (savedInstanceState == null) CatchDev.setScreen(intent.getStringExtra(EXTRA_NAME))
        setContentView(
            Button(this).apply {
                text = "Close ${intent.getStringExtra(EXTRA_NAME)}"
                setOnClickListener {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_NAME, "Receipt"))
                    finish()
                }
            },
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        CatchDev.setScreen(intent.getStringExtra(EXTRA_NAME))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        CatchDev.setScreen(data?.getStringExtra(EXTRA_NAME))
    }

    companion object {
        private const val EXTRA_NAME = "name"

        /** The screen called [name]. */
        fun intent(context: Context, name: String, type: Class<out Activity> = NamedHostActivity::class.java): Intent =
            Intent(context, type).putExtra(EXTRA_NAME, name)
    }
}

/** The same, letting the screen below it show through (its theme, in the manifest). */
class TranslucentHostActivity : NamedHostActivity()
