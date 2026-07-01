package dev.catchdev

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min

/** Hands the (large) screenshot bitmap to/from [AnnotateActivity] without an Intent extra. */
internal object AnnotateBridge {
    var input: Bitmap? = null
    var output: Bitmap? = null
}

/**
 * Full-screen dark annotation editor opened from a screenshot thumbnail: box / arrow / pen /
 * blur tools + three ink colors, flattening the result onto the screenshot at native
 * resolution.
 */
class AnnotateActivity : Activity() {
    private var source: Bitmap? = null
    private lateinit var imageView: ImageView
    private lateinit var drawing: DrawingView
    private val toolButtons = mutableMapOf<DrawingView.Tool, Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = AnnotateBridge.input
        AnnotateBridge.input = null // don't retain a full-screen bitmap past this read
        val shot = source
        if (shot == null) {
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0a0a0b"))
            fitsSystemWindows = true
        }

        // Top bar
        root.addView(buildTopBar())

        // Canvas (image + drawing overlay)
        val canvasFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(16f)
                setColor(Color.parseColor("#1a1a1f"))
            }
        }
        imageView = ImageView(this).apply {
            setImageBitmap(shot)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Screenshot"
        }
        drawing = DrawingView(this)
        canvasFrame.addView(imageView, FrameLayout.LayoutParams(MATCH, MATCH))
        canvasFrame.addView(drawing, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(canvasFrame, LinearLayout.LayoutParams(MATCH, 0, 1f).apply {
            setMargins(dpI(14), dpI(8), dpI(14), dpI(8))
        })

        // Tools
        root.addView(buildToolbar())

        setContentView(root)
        selectTool(DrawingView.Tool.BOX)
        drawing.strokeColor = Color.parseColor("#f43f5e")
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpI(16), dpI(12), dpI(16), dpI(8))
        }
        val cancel = textButton("Cancel", Color.WHITE) { finish() }
        cancel.tag = "catchdev.annotate.cancel"
        val title = TextView(this).apply {
            text = "Annotate"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
        }
        val done = textButton("Done", Color.parseColor("#4ade80")) { finishWithResult() }
        done.tag = "catchdev.annotate.done"
        bar.addView(cancel)
        bar.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        bar.addView(done)
        return bar
    }

    private fun buildToolbar(): View {
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dpI(12), dpI(12), dpI(12), dpI(20))
        }
        for ((tool, label) in listOf(
            DrawingView.Tool.BOX to "▭",
            DrawingView.Tool.ARROW to "↗",
            DrawingView.Tool.PEN to "✎",
            DrawingView.Tool.BLUR to "◍",
        )) {
            val b = Button(this).apply {
                text = label
                setTextColor(Color.parseColor("#d4d4d8"))
                setOnClickListener { selectTool(tool) }
            }
            toolButtons[tool] = b
            tools.addView(b, LinearLayout.LayoutParams(dpI(48), dpI(48)).apply { setMargins(dpI(4), 0, dpI(4), 0) })
        }
        for (hex in listOf("#f43f5e", "#fbbf24", "#fafafa")) {
            val swatch = View(this).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor(hex)) }
                setOnClickListener { drawing.strokeColor = Color.parseColor(hex) }
            }
            tools.addView(swatch, LinearLayout.LayoutParams(dpI(28), dpI(28)).apply { setMargins(dpI(6), 0, dpI(6), 0) })
        }
        return tools
    }

    private fun selectTool(tool: DrawingView.Tool) {
        drawing.tool = tool
        for ((t, b) in toolButtons) {
            b.setBackgroundColor(if (t == tool) Color.parseColor("#f43f5e") else Color.parseColor("#1c1c20"))
            b.setTextColor(if (t == tool) Color.WHITE else Color.parseColor("#d4d4d8"))
        }
    }

    private fun finishWithResult() {
        AnnotateBridge.output = flatten()
        setResult(Activity.RESULT_OK)
        finish()
    }

    /** Composite the annotations onto the screenshot at native resolution. */
    private fun flatten(): Bitmap? {
        val shot = source ?: return null
        val viewW = imageView.width.toFloat()
        val viewH = imageView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return shot
        val out = Bitmap.createBitmap(shot.width, shot.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(shot, 0f, 0f, null)
        val scale = min(viewW / shot.width, viewH / shot.height)
        val dx = (viewW - shot.width * scale) / 2f
        val dy = (viewH - shot.height * scale) / 2f
        val matrix = Matrix().apply {
            postTranslate(-dx, -dy)
            postScale(1f / scale, 1f / scale)
        }
        canvas.save()
        canvas.concat(matrix)
        drawing.renderTo(canvas)
        canvas.restore()
        return out
    }

    private fun textButton(label: String, color: Int, onClick: () -> Unit) =
        Button(this).apply {
            text = label
            setTextColor(color)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { onClick() }
        }

    private fun dp(v: Float) = v * resources.displayMetrics.density
    private fun dpI(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
