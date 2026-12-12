package dev.catchdev

import android.app.Activity
import android.app.Dialog
import android.view.Window
import android.os.Bundle
import android.view.View
import android.view.WindowManager

/**
 * A host app's screen, painted one solid colour so a test can tell a real capture of it from a
 * blank or failed one. Lives in the androidTest sources only — never in the library.
 */
class CaptureHostActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A screen the host marked as sensitive, when the test asks for one.
        if (intent.getBooleanExtra(EXTRA_SECURE, false)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(View(this).apply { setBackgroundColor(HOST_COLOR) })
        // A dialog shown as the screen is created, as a consent dialog is, and as every dialog
        // fragment is again after a rotation. Android adds its window before the activity's own.
        if (intent.hasExtra(EXTRA_DIALOG_AT_START)) {
            dialogAtStart = Dialog(this).apply {
                requestWindowFeature(Window.FEATURE_NO_TITLE)
                if (intent.getBooleanExtra(EXTRA_DIALOG_AT_START, false)) window!!.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setContentView(
                    View(context).apply {
                        setBackgroundColor(DIALOG_COLOR)
                        minimumWidth = resources.displayMetrics.widthPixels / 2
                        minimumHeight = resources.displayMetrics.widthPixels / 2
                    },
                )
                show()
            }
        }
    }

    private var dialogAtStart: Dialog? = null

    override fun onDestroy() {
        dialogAtStart?.dismiss()
        super.onDestroy()
    }

    companion object {
        /** Opaque, and nothing like the reporter's or the platform's colours. */
        const val HOST_COLOR = 0xFF2E7D32.toInt()

        /** Boolean extra: show this screen with `FLAG_SECURE`, as a password or payment screen would be. */
        const val EXTRA_SECURE = "secure"

        /** Boolean extra: show a dialog from `onCreate`; true makes that dialog secure. */
        const val EXTRA_DIALOG_AT_START = "dialogAtStart"

        /** Opaque, and nothing like [HOST_COLOR]. */
        const val DIALOG_COLOR = 0xFF6A1B9A.toInt()
    }
}
