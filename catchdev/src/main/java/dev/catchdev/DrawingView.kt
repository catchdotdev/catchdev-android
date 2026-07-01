package dev.catchdev

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Annotation overlay supporting box / arrow / pen / blur tools and a stroke color. Records
 * annotations from touch and draws them on top of the screenshot; [renderTo] re-draws them
 * for compositing onto the native-resolution screenshot in [ReporterActivity].
 */
class DrawingView
    @JvmOverloads
    constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

        enum class Tool { PEN, BOX, ARROW, BLUR }

        var tool: Tool = Tool.BOX
        var strokeColor: Int = Color.RED

        private sealed class Anno {
            class Pen(val path: Path, val color: Int) : Anno()
            class Box(val rect: RectF, val color: Int) : Anno()
            class Arrow(val sx: Float, val sy: Float, val ex: Float, val ey: Float, val color: Int) : Anno()
            class Blur(val rect: RectF) : Anno()
        }

        private val annotations = mutableListOf<Anno>()
        private var current: Anno? = null
        private var startX = 0f
        private var startY = 0f

        private val strokePaint = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 12f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isAntiAlias = true
        }
        private val fillPaint = Paint().apply { style = Paint.Style.FILL; isAntiAlias = true }
        // OPAQUE redaction: a translucent overlay leaves sensitive content readable in the
        // flattened JPEG, so "blur" fully covers the region (an irreversible redaction bar).
        private val blurPaint = Paint().apply { color = Color.rgb(24, 24, 27) }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = x
                    startY = y
                    if (tool == Tool.PEN) {
                        current = Anno.Pen(Path().apply { moveTo(x, y) }, strokeColor)
                    }
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    current =
                        when (tool) {
                            Tool.PEN -> (current as? Anno.Pen)?.also { it.path.lineTo(x, y) }
                            Tool.BOX -> Anno.Box(rectOf(startX, startY, x, y), strokeColor)
                            Tool.ARROW -> Anno.Arrow(startX, startY, x, y, strokeColor)
                            Tool.BLUR -> Anno.Blur(rectOf(startX, startY, x, y))
                        }
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    current?.let { annotations.add(it) }
                    current = null
                    invalidate()
                }
                else -> return false
            }
            return true
        }

        private fun rectOf(ax: Float, ay: Float, bx: Float, by: Float) =
            RectF(min(ax, bx), min(ay, by), maxOf(ax, bx), maxOf(ay, by))

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            renderTo(canvas)
        }

        /** Draw the recorded annotations into [canvas], in this view's coordinate space. */
        fun renderTo(canvas: Canvas) {
            for (anno in annotations) draw(anno, canvas)
            current?.let { draw(it, canvas) }
        }

        private fun draw(anno: Anno, canvas: Canvas) {
            when (anno) {
                is Anno.Pen -> {
                    strokePaint.color = anno.color
                    canvas.drawPath(anno.path, strokePaint)
                }
                is Anno.Box -> {
                    strokePaint.color = anno.color
                    canvas.drawRoundRect(anno.rect, 14f, 14f, strokePaint)
                }
                is Anno.Arrow -> {
                    strokePaint.color = anno.color
                    fillPaint.color = anno.color
                    canvas.drawLine(anno.sx, anno.sy, anno.ex, anno.ey, strokePaint)
                    val angle = atan2((anno.ey - anno.sy).toDouble(), (anno.ex - anno.sx).toDouble())
                    val len = 40.0
                    val spread = Math.PI / 7
                    val p = Path().apply {
                        moveTo(anno.ex, anno.ey)
                        lineTo((anno.ex - len * cos(angle - spread)).toFloat(), (anno.ey - len * sin(angle - spread)).toFloat())
                        lineTo((anno.ex - len * cos(angle + spread)).toFloat(), (anno.ey - len * sin(angle + spread)).toFloat())
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
                is Anno.Blur -> canvas.drawRect(anno.rect, blurPaint)
            }
        }

        fun undo() {
            if (annotations.isNotEmpty()) {
                annotations.removeAt(annotations.lastIndex)
                invalidate()
            }
        }

        fun clear() {
            annotations.clear()
            current = null
            invalidate()
        }
    }
