package dev.catchdev

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Freehand annotation overlay. Records [Path]s from touch and draws them on top of the
 * screenshot. Compositing is done by drawing the parent container to a bitmap (in
 * [ReporterActivity]), so this view only needs to render strokes.
 */
class DrawingView
    @JvmOverloads
    constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

        private val paint = Paint().apply {
            color = Color.RED
            style = Paint.Style.STROKE
            strokeWidth = 12f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isAntiAlias = true
        }

        private val paths = mutableListOf<Path>()
        private var activePath: Path? = null

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePath = Path().apply { moveTo(event.x, event.y) }
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    activePath?.lineTo(event.x, event.y)
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activePath?.let { paths.add(it) }
                    activePath = null
                    invalidate()
                }
                else -> return false
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            renderTo(canvas)
        }

        /** Draw the recorded strokes into [canvas], in this view's coordinate space. */
        fun renderTo(canvas: Canvas) {
            for (path in paths) canvas.drawPath(path, paint)
            activePath?.let { canvas.drawPath(it, paint) }
        }

        fun undo() {
            if (paths.isNotEmpty()) {
                paths.removeAt(paths.lastIndex)
                invalidate()
            }
        }

        fun clear() {
            paths.clear()
            activePath = null
            invalidate()
        }
    }
