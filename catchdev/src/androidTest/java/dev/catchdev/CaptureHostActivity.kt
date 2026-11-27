package dev.catchdev

import android.app.Activity
import android.os.Bundle
import android.view.View

/**
 * A host app's screen, painted one solid colour so a test can tell a real capture of it from a
 * blank or failed one. Lives in the androidTest sources only — never in the library.
 */
class CaptureHostActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(View(this).apply { setBackgroundColor(HOST_COLOR) })
    }

    companion object {
        /** Opaque, and nothing like the reporter's or the platform's colours. */
        const val HOST_COLOR = 0xFF2E7D32.toInt()
    }
}
