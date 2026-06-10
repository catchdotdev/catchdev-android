package dev.catch.catchdev

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import java.io.ByteArrayOutputStream

/** The shake-to-report feedback screen. Self-contained Activity so it works in any host app. */
class ReporterActivity : Activity() {

    private lateinit var screenshotContainer: View
    private lateinit var screenshotView: ImageView
    private lateinit var drawingView: DrawingView
    private lateinit var messageField: EditText
    private lateinit var sendButton: Button
    private lateinit var cancelButton: Button
    private lateinit var progress: ProgressBar

    private var screenshot: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.catchdev_activity_reporter)

        screenshotContainer = findViewById(R.id.catchdev_screenshot_container)
        screenshotView = findViewById(R.id.catchdev_screenshot)
        drawingView = findViewById(R.id.catchdev_drawing)
        messageField = findViewById(R.id.catchdev_message)
        sendButton = findViewById(R.id.catchdev_send)
        cancelButton = findViewById(R.id.catchdev_cancel)
        progress = findViewById(R.id.catchdev_progress)

        screenshot = CatchDev.consumePendingScreenshot()
        if (screenshot != null) {
            screenshotView.setImageBitmap(screenshot)
        } else {
            screenshotContainer.visibility = View.GONE
        }

        cancelButton.setOnClickListener { finish() }
        findViewById<Button>(R.id.catchdev_undo).setOnClickListener { drawingView.undo() }
        findViewById<Button>(R.id.catchdev_clear).setOnClickListener { drawingView.clear() }
        sendButton.setOnClickListener { submit() }
    }

    private fun submit() {
        val message = messageField.text.toString().trim()
        if (message.isEmpty()) {
            messageField.error = getString(R.string.catchdev_hint)
            messageField.requestFocus()
            return
        }
        setLoading(true)
        val imageBytes = if (screenshot != null) compose()?.let(::encodeJpeg) else null
        CatchDev.submit(message, imageBytes) { result ->
            runOnUiThread {
                setLoading(false)
                result.fold(
                    onSuccess = { finish() },
                    onFailure = { presentError(it) },
                )
            }
        }
    }

    /** Flatten the displayed screenshot + annotation by drawing the container to a bitmap. */
    private fun compose(): Bitmap? {
        if (screenshotContainer.width <= 0 || screenshotContainer.height <= 0) return screenshot
        val bitmap = Bitmap.createBitmap(
            screenshotContainer.width,
            screenshotContainer.height,
            Bitmap.Config.ARGB_8888,
        )
        screenshotContainer.draw(Canvas(bitmap))
        return bitmap
    }

    private fun encodeJpeg(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return out.toByteArray()
    }

    private fun setLoading(loading: Boolean) {
        progress.visibility = if (loading) View.VISIBLE else View.GONE
        sendButton.isEnabled = !loading
        cancelButton.isEnabled = !loading
        messageField.isEnabled = !loading
    }

    private fun presentError(error: Throwable) {
        val message = when {
            error is CatchDevError.Transport -> getString(R.string.catchdev_error_network)
            error is CatchDevError.Server && (error.status == 401 || error.status == 403) ->
                getString(R.string.catchdev_error_auth)
            else -> getString(R.string.catchdev_error_generic)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.catchdev_error_title)
            .setMessage(message)
            .setPositiveButton(R.string.catchdev_ok, null)
            .show()
    }
}
