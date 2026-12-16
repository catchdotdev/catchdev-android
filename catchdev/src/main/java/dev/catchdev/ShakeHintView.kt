package dev.catchdev

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The "Shake to Report" hint: a small pill, a phone that sticks out of it and "Shake" over "Report"
 * beside it, in the bottom end corner of the app's own window. It slides in from past the end edge,
 * its phone swings and shakes, a report sheet comes up on the phone's screen, and it slides out
 * again ([ShakeHintMotion]). One View that draws itself, so it sits in any activity: a plain one,
 * an AppCompat one, or one whose content is Compose.
 *
 * It is a notice, not a control. It takes no touch: every one goes through to the app's view under
 * it, a bottom bar's last tab, say ([dispatchTouchEvent]). It is never focused, so a keyboard's Tab
 * and a D-pad pass it by. A screen reader says its words once, as it slides in
 * ([announceForAccessibility]), and finds nothing to focus or to double-tap: a double tap on a
 * node that takes no click is a tap at its middle, which would reach the app's view under it. It
 * needs no permission: it is a child of the activity's own root view.
 *
 * The pill is [PILL_WIDTH_DP] by [PILL_HEIGHT_DP], whatever the font size. The view is larger by
 * [REACH_DP] on every side, room for the phone that sticks out and for the shadows, all of it
 * see-through. Its look is the SDK's own, dark on a light app and light on a dark one; the corner
 * radius and colours the server still sends for older SDKs are not used. Its words are string
 * resources an app can replace with its own (a translation): `catchdev_shake_hint_shake`,
 * `catchdev_shake_hint_report`, and `catchdev_shake_hint`, which a screen reader says.
 */
@SuppressLint("ViewConstructor")
internal class ShakeHintView(context: Context, dark: Boolean) : View(context) {
    /** The design's colours. Read by the tests. */
    val pillColor: Int = if (dark) LIGHT else DARK
    val wordsColor: Int = if (dark) DARK else LIGHT
    val dimWordsColor: Int = if (dark) DIM_ON_LIGHT else DIM_ON_DARK
    private val dark = dark

    private val density = resources.displayMetrics.density
    val pillWidthPx: Int = (PILL_WIDTH_DP * density).roundToInt()
    val pillHeightPx: Int = (PILL_HEIGHT_DP * density).roundToInt()
    private val reachPx: Int = (REACH_DP * density).roundToInt()

    /** The two words it draws: an app's own, or a translation, when it gives them. */
    val words: List<String> = listOf(
        context.getString(R.string.catchdev_shake_hint_shake),
        context.getString(R.string.catchdev_shake_hint_report),
    )
    private val shake get() = words[0]
    private val report get() = words[1]

    /** Where its parts are now. Read by the tests. */
    var pose: ShakeHintMotion.Pose = ShakeHintMotion.REST
        private set

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Made once: a gradient is the same in every frame, in the phone's own coordinates.
    private val rimShader = LinearGradient(0.5f, 1f, 23.5f, 47f, intArrayOf(0xFFFAFAFA.toInt(), 0xFFA1A1AA.toInt(), 0xFFE4E4E7.toInt()), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
    private val screenShader = LinearGradient(2.6f, 3.1f, 21.4f, 44.9f, 0xFFA855F7.toInt(), 0xFFEC4899.toInt(), Shader.TileMode.CLAMP)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f
        letterSpacing = -0.01f // -0.12 at 12
        typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, 600, false)
        } else {
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    /**
     * How wide the words are drawn, in dp: an app's own words that are longer than the pill has
     * room for are drawn narrower, never past its end.
     */
    val wordsWidthDp: Float

    init {
        val widest = words.maxOf { text.measureText(it) }
        if (widest > WORDS_ROOM_DP) text.textScaleX = WORDS_ROOM_DP / widest
        wordsWidthDp = words.maxOf { text.measureText(it) }
    }

    private val path = Path()
    private val box = RectF()

    init {
        id = R.id.catchdev_shake_hint
        isClickable = false
        isFocusable = false
        contentDescription = context.getString(R.string.catchdev_shake_hint)
        // Announced, not explored: see the class's comment. The words stay its content description.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // Shadows of shapes are drawn by the GPU from Android 9; before, by software.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(pillWidthPx + 2 * reachPx, pillHeightPx + 2 * reachPx)
    }

    // MARK: drawing, in dp from the pill's top left corner

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(reachPx.toFloat(), reachPx.toFloat())
        canvas.scale(density, density)
        drawPill(canvas)
        drawPhone(canvas)
        drawWords(canvas)
        canvas.restore()
    }

    private fun drawPill(canvas: Canvas) {
        val w = PILL_WIDTH_DP.toFloat()
        val h = PILL_HEIGHT_DP.toFloat()
        val r = h / 2
        paint.reset()
        paint.isAntiAlias = true
        paint.color = pillColor
        // The wide, soft shadow: the pill's shape 6 smaller all round (a spread of -6), 8 lower.
        box.set(6f, 6f, w - 6, h - 6)
        if (dark) {
            paint.setShadowLayer(blur(20f), 0f, 8f, Color.argb(153, 0, 0, 0))
        } else {
            paint.setShadowLayer(blur(18f), 0f, 8f, withAlpha(DARK, 0.38f))
        }
        canvas.drawRoundRect(box, r - 6, r - 6, paint)
        box.set(0f, 0f, w, h)
        if (dark) paint.clearShadowLayer() else paint.setShadowLayer(blur(2f), 0f, 1f, withAlpha(DARK, 0.16f))
        canvas.drawRoundRect(box, r, r, paint)
        paint.clearShadowLayer()
        if (!dark) {
            // A hairline of white along the inside of the top edge: the pill, less itself half a
            // point lower, inside the pill.
            canvas.save()
            path.reset()
            path.addRoundRect(box, r, r, Path.Direction.CW)
            canvas.clipPath(path)
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            path.addRoundRect(box, r, r, Path.Direction.CW)
            path.addRoundRect(RectF(0f, 0.5f, w, h + 0.5f), r, r, Path.Direction.CW)
            paint.color = Color.argb(51, 255, 255, 255)
            canvas.drawPath(path, paint)
            path.fillType = Path.FillType.WINDING
            canvas.restore()
        }
    }

    private fun drawPhone(canvas: Canvas) {
        canvas.save()
        // The phone's 24 by 48 box, its top left corner 7 in and 6 above the pill, turned about
        // (12, 33.6) of it.
        canvas.translate(7f, -6f)
        canvas.rotate(pose.angle.toFloat(), 12f, 33.6f)

        // Rim, with the phone's shadow under it.
        paint.reset()
        paint.isAntiAlias = true
        box.set(0.5f, 1f, 23.5f, 47f)
        // The shadow first, from a black rim: a shadow layer on a paint with a shader takes the
        // shader's colours, and the phone cast a grey glow.
        // Half a dp inside the rim, so no dark edge shows around it.
        paint.color = Color.BLACK
        paint.setShadowLayer(blur(1.5f), 0f, 1.5f, Color.argb(92, 0, 0, 0))
        box.inset(0.5f, 0.5f)
        canvas.drawRoundRect(box, 6.5f, 6.5f, paint)
        box.inset(-0.5f, -0.5f)
        paint.clearShadowLayer()
        paint.shader = rimShader
        canvas.drawRoundRect(box, 7f, 7f, paint)
        paint.shader = null
        rounded(canvas, 1.4f, 1.9f, 21.2f, 44.2f, 6.1f, DARK)

        // Screen.
        val screen = RectF(2.6f, 3.1f, 21.4f, 44.9f)
        paint.shader = screenShader
        canvas.drawRoundRect(screen, 4.9f, 4.9f, paint)
        paint.shader = null

        canvas.save()
        path.reset()
        path.addRoundRect(screen, 4.9f, 4.9f, Path.Direction.CW)
        canvas.clipPath(path)
        // Three lines standing in for the app.
        val line = Color.argb(87, 255, 255, 255)
        rounded(canvas, 5.8f, 8.4f, 8f, 1.8f, 0f, line)
        rounded(canvas, 5.8f, 12.4f, 12.4f, 1.8f, 0f, line)
        rounded(canvas, 5.8f, 16.4f, 10f, 1.8f, 0f, line)
        // The report sheet, as one, below its place by the pose's offset.
        canvas.translate(0f, pose.sheetOffset.toFloat())
        rounded(canvas, 3.8f, 24.4f, 16.4f, 19.3f, 3.8f, Color.WHITE)
        rounded(canvas, 6.2f, 27.6f, 7f, 1.8f, 0f, 0xFF3F3F46.toInt())
        rounded(canvas, 6.2f, 31.4f, 11.6f, 1.6f, 0f, 0xFFD4D4D8.toInt())
        rounded(canvas, 6.2f, 37f, 11.6f, 4.2f, 2.1f, DARK)
        canvas.restore()
        canvas.restore()
    }

    private fun drawWords(canvas: Canvas) {
        val lineHeight = 12.5f
        val top = (PILL_HEIGHT_DP - 2 * lineHeight) / 2
        val metrics = text.fontMetrics
        val baseline = (lineHeight - (metrics.descent - metrics.ascent)) / 2 - metrics.ascent
        text.color = wordsColor
        canvas.drawText(shake, 39f + pose.wordOffset.toFloat(), top + baseline, text)
        text.color = reportColor(pose.reportBrightness)
        canvas.drawText(report, 39f, top + lineHeight + baseline, text)
    }

    /** The colour of "Report": the dim one, brighter by [brightness]. */
    fun reportColor(brightness: Double): Int {
        val k = brightness.coerceIn(0.0, 1.0).toFloat()
        fun mix(from: Int, to: Int) = (from + (to - from) * k).roundToInt()
        return Color.rgb(
            mix(Color.red(dimWordsColor), Color.red(wordsColor)),
            mix(Color.green(dimWordsColor), Color.green(wordsColor)),
            mix(Color.blue(dimWordsColor), Color.blue(wordsColor)),
        )
    }

    private fun rounded(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, r: Float, color: Int) {
        paint.shader = null
        paint.color = color
        box.set(x, y, x + w, y + h)
        canvas.drawRoundRect(box, r, r, paint)
    }

    /**
     * The radius Android blurs a shadow by for a CSS blur of [css]. CSS blurs by a standard
     * deviation of half its value; Android by 0.57735 × its radius + 0.5 (Skia's conversion).
     */
    private fun blur(css: Float): Float = max(0.1f, (css / 2f - 0.5f) / 0.57735f)

    private fun withAlpha(color: Int, alpha: Float): Int = Color.argb((alpha * 255).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))

    // MARK: motion

    private var started = 0L
    private var holdS = ShakeHintMotion.DESIGNED_HOLD_S
    private var reducesMotion = false
    private var direction = 1f
    private var awayPx = 0f
    private var running = false
    private var leftThen: Runnable? = null

    private val frame = object : Runnable {
        override fun run() {
            if (!running) return
            val elapsed = (SystemClock.uptimeMillis() - started) / 1000.0
            val next = ShakeHintMotion.pose(elapsed, holdS, reducesMotion)
            if (next != pose) apply(next) // at rest nothing is drawn again, however long the rest
            if (elapsed < ShakeHintMotion.duration(holdS)) postDelayed(this, FRAME_MS) else running = false
        }
    }

    /** Put the parts where [pose] says. */
    fun apply(pose: ShakeHintMotion.Pose) {
        this.pose = pose
        val offset = pose.offset.toFloat() * density
        // Far enough to be off the screen at the ends, however much the window keeps clear.
        val stretch = max(1f, awayPx / (ShakeHintMotion.AWAY.toFloat() * density))
        translationX = direction * if (offset > 0) offset * stretch else offset
        alpha = pose.opacity.toFloat()
        invalidate()
    }

    /** Whether the motion is running. */
    val isPlaying: Boolean get() = running

    /** How long it has been since the motion started, in seconds. */
    private fun elapsedS(): Double = (SystemClock.uptimeMillis() - started) / 1000.0

    /** Text, never a button, wherever a tool that lists every view finds it: it does nothing when pressed. */
    override fun getAccessibilityClassName(): CharSequence = android.widget.TextView::class.java.name

    /** No touch is the hint's: false, so its parent hands each one to the view under it. */
    @SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(event: MotionEvent): Boolean = false

    /** The window's root view while the hint is in it. */
    private var decor: FrameLayout? = null

    /** The root view was laid out again: what covers its edges may have changed (a keyboard, a bar hidden). */
    private val rootLaidOut = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        // After the layout that is under way, which a change made now would be too late for.
        post { keepClear() }
    }

    /**
     * Put it in [activity]'s window and slide it in from the end edge. False, with nothing added,
     * when the window isn't one it can be put in (none, or not laid out yet).
     *
     * It goes in the window's root view, which is the whole window whether or not the app draws
     * edge to edge, and keeps clear of the system bars, the cutout and the keyboard by itself,
     * also when they change while it shows ([place]).
     * With animations turned off on the device, Android ends each one as it starts: the hint
     * simply appears.
     */
    fun attach(activity: Activity, holdMs: Long = ShakeHint.VISIBLE_MS): Boolean {
        val decor = activity.window?.decorView as? FrameLayout ?: return false
        val insets = decor.rootWindowInsets ?: return false
        val size = pillWidthPx + 2 * reachPx
        val params = FrameLayout.LayoutParams(size, pillHeightPx + 2 * reachPx, Gravity.BOTTOM or Gravity.END)
        layoutParams = params
        this.decor = decor
        place(insets)
        decor.addView(this, params)
        decor.addOnLayoutChangeListener(rootLaidOut)

        val (left, right, _) = keepClearOf(insets)
        val rightToLeft = decor.layoutDirection == View.LAYOUT_DIRECTION_RTL
        direction = if (rightToLeft) -1f else 1f
        awayPx = (pillWidthPx + dp(MARGIN_DP) + if (rightToLeft) left else right).toFloat()
        holdS = holdMs / 1000.0
        reducesMotion = reducesMotion(activity)
        started = SystemClock.uptimeMillis()
        running = true
        apply(ShakeHintMotion.pose(0.0, holdS, reducesMotion))
        postDelayed(frame, FRAME_MS)
        announceForAccessibility(contentDescription)
        return true
    }

    /**
     * Set its margins so that it is [MARGIN_DP] inside whatever [insets] say covers the window's
     * edges. Does nothing when they are what they were.
     */
    fun place(insets: WindowInsets) {
        val params = layoutParams as? FrameLayout.LayoutParams ?: return
        val (left, right, bottom) = keepClearOf(insets)
        val margin = dp(MARGIN_DP) - reachPx
        val below = max(bottom, appBarHeight()) + dp(BOTTOM_GAP_DP) - reachPx
        if (params.leftMargin == left + margin && params.rightMargin == right + margin && params.bottomMargin == below) return
        params.setMargins(left + margin, 0, right + margin, below)
        if (parent != null) layoutParams = params // asks for a layout
    }

    /**
     * How far from the bottom of the window the app's own bottom bar reaches: a bottom navigation
     * bar, a bottom app bar, or a toolbar, at the bottom of the screen and at least half as wide.
     * 0 when there is none, and in a screen made with Compose, whose bars are no views of their own.
     */
    private fun appBarHeight(): Int {
        val decor = decor ?: return 0
        val content = decor.findViewById<ViewGroup>(android.R.id.content) ?: return 0
        if (decor.height <= 0) return 0
        val origin = IntArray(2)
        decor.getLocationInWindow(origin)
        val bottomOfContent = IntArray(2).also { content.getLocationInWindow(it) }[1] - origin[1] + content.height
        var highest = 0
        val at = IntArray(2)
        fun visit(view: View, depth: Int) {
            if (view.visibility != VISIBLE || view.alpha < 0.01f || depth > 40) return
            if (isBottomBar(view) && view.width >= decor.width / 2) {
                view.getLocationInWindow(at)
                val top = at[1] - origin[1]
                if (top + view.height >= bottomOfContent - dp(2) && top > decor.height / 2) {
                    highest = max(highest, decor.height - top)
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
        }
        visit(content, 0)
        return highest.coerceAtMost(decor.height / 3)
    }

    /** Android tells the window's views that what covers its edges changed. Nothing is taken from the others. */
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        try {
            // What reaches a child of the root view may already have the bars taken out of it,
            // which the window's own never have: whichever keeps the hint clearer.
            place(clearest(insets, rootWindowInsets))
        } catch (error: Throwable) {
            CatchDev.log("shake hint: placing it failed (${error.javaClass.simpleName})")
        }
        return super.onApplyWindowInsets(insets)
    }

    /** Of two accounts of what covers the window's edges, the one that covers more at the bottom. */
    private fun clearest(given: WindowInsets, root: WindowInsets?): WindowInsets =
        if (root != null && keepClearOf(root).third >= keepClearOf(given).third) root else given

    private fun keepClear() {
        try {
            if (parent != null) rootWindowInsets?.let(::place)
        } catch (error: Throwable) {
            CatchDev.log("shake hint: placing it failed (${error.javaClass.simpleName})")
        }
    }

    /**
     * It leaves by itself: [then] runs once it is out, at the end of its motion, unless [detach]
     * came first.
     */
    fun slideOut(then: () -> Unit) {
        leftThen?.let(::removeCallbacks)
        val left = Runnable {
            running = false
            apply(ShakeHintMotion.pose(ShakeHintMotion.duration(holdS), holdS, reducesMotion)) // out, whatever frame came last
            then()
        }
        leftThen = left
        val remainingMs = ((ShakeHintMotion.duration(holdS) - elapsedS()) * 1000).toLong()
        postDelayed(left, max(0L, remainingMs))
    }

    /** Take it out of the window at once, with no animation. */
    fun detach() {
        try {
            running = false
            removeCallbacks(frame)
            leftThen?.let(::removeCallbacks) // a hint taken out runs no end action
            leftThen = null
            decor?.removeOnLayoutChangeListener(rootLaidOut)
            decor = null
        } finally {
            // Whatever the tidying up came to, the hint leaves the window: one that stayed would
            // be in the reporter's picture of it.
            (parent as? ViewGroup)?.removeView(this)
        }
    }

    /** Left, right and bottom of what covers the window's edges: system bars, cutout, keyboard. */
    private fun keepClearOf(insets: WindowInsets): Triple<Int, Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val covered = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
            )
            return Triple(covered.left, covered.right, covered.bottom)
        }
        @Suppress("DEPRECATION")
        var covered = Triple(insets.systemWindowInsetLeft, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            insets.displayCutout?.let { cutout ->
                covered = Triple(
                    max(covered.first, cutout.safeInsetLeft),
                    max(covered.second, cutout.safeInsetRight),
                    max(covered.third, cutout.safeInsetBottom),
                )
            }
        }
        return covered
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    companion object {
        const val PILL_WIDTH_DP = 92
        const val PILL_HEIGHT_DP = 36

        /** How far its drawing reaches past the pill: the phone, swung as far as it goes, and the shadows. */
        const val REACH_DP = 24
        const val MARGIN_DP = 16
        const val BOTTOM_GAP_DP = 12

        /**
         * How often it is drawn anew while it moves: about every frame. By the clock, not by the
         * display's frames ([postOnAnimation]): those come as fast as they are asked for under
         * Robolectric, which moved its clock on with each, and a test's second passed in one go.
         */
        const val FRAME_MS = 16L

        /** The room the words have: from where they start, 39 dp in, to 8 dp before the pill's end. */
        const val WORDS_ROOM_DP = PILL_WIDTH_DP - 39f - 8f // 45

        /** How long it takes to come in. */
        val SLIDE_MS = (ShakeHintMotion.IN_S * 1000).toLong()

        /** The design's colours: dark on a light app, light on a dark one, and the dim "Report" on each. */
        val DARK = 0xFF09090B.toInt()
        val LIGHT = 0xFFFAFAFA.toInt()
        val DIM_ON_DARK = 0xFFA1A1AA.toInt()
        val DIM_ON_LIGHT = 0xFF6B6B74.toInt()

        /** For tests: reduced motion, whatever the device's setting. */
        @Volatile
        var reducesMotionForTesting: Boolean? = null

        /** Bars of an app's that sit at the bottom, by class, wherever the app got them from. */
        private val BOTTOM_BARS = setOf(
            "com.google.android.material.bottomnavigation.BottomNavigationView",
            "com.google.android.material.navigation.NavigationBarView",
            "com.google.android.material.bottomappbar.BottomAppBar",
            "androidx.appcompat.widget.Toolbar",
            "android.widget.Toolbar",
        )

        private fun isBottomBar(view: View): Boolean {
            var type: Class<*>? = view.javaClass
            while (type != null && type != View::class.java) {
                if (type.name in BOTTOM_BARS) return true
                type = type.superclass
            }
            return false
        }

        /**
         * Android has no Reduce Motion of its own. Someone who turned animations off (Settings,
         * Accessibility, Remove animations) gets the tile that only fades, as on iOS.
         */
        fun reducesMotion(context: Context): Boolean {
            reducesMotionForTesting?.let { return it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()) return true
            return try {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
            } catch (error: Throwable) {
                false
            }
        }
    }
}
