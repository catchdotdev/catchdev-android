package dev.catchdev

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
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
    private var loading = false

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

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Don't let Back finish the Activity while a submit is in flight.
        if (loading) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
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
                if (isFinishing || isDestroyed) return@runOnUiThread
                setLoading(false)
                result.fold(
                    onSuccess = { finish() },
                    onFailure = { presentError(it) },
                )
            }
        }
    }

    /**
     * Flatten the screenshot + annotation into one bitmap at the screenshot's NATIVE
     * resolution, mapping the on-screen (fitCenter) annotation back into image pixels.
     */
    private fun compose(): Bitmap? {
        val shot = screenshot ?: return null
        val viewW = screenshotView.width.toFloat()
        val viewH = screenshotView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return shot

        val out = Bitmap.createBitmap(shot.width, shot.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE) // opaque base so JPEG has no black letterbox
        canvas.drawBitmap(shot, 0f, 0f, null)

        val scale = minOf(viewW / shot.width, viewH / shot.height)
        val dx = (viewW - shot.width * scale) / 2f
        val dy = (viewH - shot.height * scale) / 2f
        val matrix = Matrix().apply {
            postTranslate(-dx, -dy)
            postScale(1f / scale, 1f / scale)
        }
        canvas.save()
        canvas.concat(matrix)
        drawingView.renderTo(canvas)
        canvas.restore()
        return out
    }

    private fun encodeJpeg(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return out.toByteArray()
    }

    private fun setLoading(value: Boolean) {
        loading = value
        progress.visibility = if (value) View.VISIBLE else View.GONE
        sendButton.isEnabled = !value
        cancelButton.isEnabled = !value
        messageField.isEnabled = !value
    }

    private fun presentError(error: Throwable) {
        if (isFinishing || isDestroyed) return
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
