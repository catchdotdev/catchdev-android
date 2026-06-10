package dev.catch.catchdev.example

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.catch.catchdev.CatchDev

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
    }
}
