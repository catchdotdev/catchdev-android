package dev.catchdev.example

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.catchdev.CatchDev

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Paste your App access key from the catch.dev dashboard (App → API Keys).
        // For a local backend, pass an endpoint:
        //   CatchDev.start(this, "ck_...", "http://10.0.2.2:4000")  // 10.0.2.2 = host from the emulator
        CatchDev.start(this, "ck_replace_me")
        CatchDev.setEnvironment("development")

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        layout.addView(
            TextView(this).apply {
                text = "Shake the device to report feedback"
                gravity = Gravity.CENTER
            },
        )
        layout.addView(
            Button(this).apply {
                text = "Send feedback manually"
                setOnClickListener { CatchDev.presentReporter() }
            },
        )
        setContentView(layout)

        // Open the reporter straight away, for iterating on the modal itself without re-tapping
        // the button on every run. Set it in the Android Studio run configuration's
        // "Launch Flags" field:  --ez openReporter true
        // (or from a shell: adb shell am start -n dev.catchdev.example/.MainActivity --ez openReporter true)
        if (intent?.getBooleanExtra(EXTRA_OPEN_REPORTER, false) == true) {
            // Post it: presentReporter screenshots the current window, which has nothing in it
            // until this Activity has actually laid out and drawn.
            layout.post { CatchDev.presentReporter() }
        }
    }

    private companion object {
        const val EXTRA_OPEN_REPORTER = "openReporter"
    }
}
