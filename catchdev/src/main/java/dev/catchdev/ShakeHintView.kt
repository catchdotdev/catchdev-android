package dev.catchdev

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The "Shake to Report" hint: a small square tile, a shaking phone above its words on two lines,
 * in the bottom end corner of the app's own window. Plain Views built in code, so it sits in any activity: a plain
 * one, an AppCompat one, or one whose content is Compose.
 *
 * It is a notice, not a control. It takes no touch: every one goes through to the app's view under
 * it, a bottom bar's last tab, say ([dispatchTouchEvent]). It is never focused, so a keyboard's Tab
 * and a D-pad pass it by. A screen reader says its words once, as it slides in
 * ([announceForAccessibility]), and finds nothing to focus or to double-tap: a double tap on a
 * node that takes no click is a tap at its middle, which would reach the app's view under it. It
 * needs no permission: it is a child of the activity's own root view.
 *
 * The tile is [TILE_DP] wide and at least as high, and grows with the person's font size up to
 * [MOST_GROWTH] times that ([tileWidthPx]); the view is the tile, with no margin of its own around
 * it. The text can be replaced by the app: it is the string resource `catchdev_shake_hint`, which
 * an app overrides by giving a string of the same name in its own resources. It wraps to two lines
 * at most, and a longer one ends in an ellipsis.
 */
@SuppressLint("ViewConstructor")
internal class ShakeHintView(context: Context, config: ShakeHintConfig, dark: Boolean) : LinearLayout(context) {
    /** What it was drawn with. Read by the tests. */
    val tileColor: Int = config.backgroundColor ?: if (dark) LIGHT else DARK
    val contentColor: Int = config.textColor ?: if (dark) DARK else LIGHT

    /**
     * How much the person's font size grows the tile: what [TEXT_SP] becomes on this device (Android
     * 14 grows large sizes less than small ones), from 1 to [MOST_GROWTH]. The words, the phone and
     * the tile grow together, so the words keep their two lines in it.
     */
    val growth: Float = run {
        val metrics = resources.displayMetrics
        val grown = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TEXT_SP, metrics) / (TEXT_SP * metrics.density)
        grown.coerceIn(1f, MOST_GROWTH)
    }

    /** [TILE_DP], grown by [growth]. */
    val tileWidthPx: Int = (TILE_DP * growth * resources.displayMetrics.density).roundToInt()
    val cornerRadiusPx: Float = min(config.cornerRadiusDp * resources.displayMetrics.density, tileWidthPx / 2f)

    private val icon = ImageView(context)
    private var wiggle: ObjectAnimator? = null

    /** How far off its place it starts and ends: its own width and its margin, towards the end edge. */
    private var offScreen = 0f

    init {
        val label = context.getString(R.string.catchdev_shake_hint)
        id = R.id.catchdev_shake_hint
        orientation = VERTICAL
        gravity = Gravity.CENTER
        minimumHeight = tileWidthPx // square at least, also for words that take one line
        background = GradientDrawable().apply {
            setColor(tileColor)
            cornerRadius = cornerRadiusPx
        }
        setPadding(dp(6), dp(10), dp(6), dp(10)) // after the background, which sets a padding of its own
        elevation = dp(4).toFloat()
        isClickable = false
        isFocusable = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        contentDescription = label
        // Announced, not explored: see the class's comment. The words stay its content description.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO

        icon.setImageResource(R.drawable.catchdev_ic_shake)
        icon.imageTintList = ColorStateList.valueOf(contentColor)
        icon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val iconSize = (ICON_DP * growth * resources.displayMetrics.density).roundToInt()
        addView(icon, LayoutParams(iconSize, iconSize))

        val text = TextView(context).apply {
            this.text = label
            setTextColor(contentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, TEXT_SP * growth * resources.displayMetrics.density)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(text, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
    }

    /** Text, never a button, wherever a tool that lists every view finds it: it does nothing when pressed. */
    override fun getAccessibilityClassName(): CharSequence = TextView::class.java.name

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
    fun attach(activity: Activity): Boolean {
        val decor = activity.window?.decorView as? FrameLayout ?: return false
        val insets = decor.rootWindowInsets ?: return false
        val params = FrameLayout.LayoutParams(
            tileWidthPx,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END,
        )
        layoutParams = params
        place(insets)
        decor.addView(this, params)
        this.decor = decor
        decor.addOnLayoutChangeListener(rootLaidOut)

        val (left, right, _) = keepClearOf(insets)
        val margin = dp(MARGIN_DP)
        measure(MeasureSpec.makeMeasureSpec(tileWidthPx, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val rightToLeft = decor.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val distance = (measuredWidth + margin + if (rightToLeft) left else right).toFloat()
        offScreen = if (rightToLeft) -distance else distance
        translationX = offScreen
        animate().translationX(0f).setDuration(SLIDE_MS).setInterpolator(DecelerateInterpolator()).start()
        wiggle = ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, -16f, 14f, -10f, 8f, 0f).apply {
            startDelay = SLIDE_MS
            duration = 700
            start()
        }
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
        val margin = dp(MARGIN_DP)
        val below = bottom + margin
        if (params.leftMargin == left + margin && params.rightMargin == right + margin && params.bottomMargin == below) return
        params.setMargins(left + margin, 0, right + margin, below)
        if (parent != null) layoutParams = params // asks for a layout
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

    /** Slide it back out; [then] runs once it is out, unless [detach] came first. */
    fun slideOut(then: () -> Unit) {
        animate().translationX(offScreen).setDuration(SLIDE_MS).withEndAction(then).start()
    }

    /** Take it out of the window at once, with no animation. */
    fun detach() {
        try {
            animate().cancel() // a cancelled animation doesn't run its end action
            wiggle?.cancel()
            wiggle = null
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        /** The tile's width at the default font size, as the iOS SDK's (72 pt). */
        const val TILE_DP = 72
        const val ICON_DP = 20
        const val TEXT_SP = 13f

        /** How much a large font size grows it: words to 16 sp, the phone to 25 dp, as on iOS. */
        const val MOST_GROWTH = 1.25f
        const val MARGIN_DP = 16
        const val SLIDE_MS = 250L

        /** The hint's own colours, zinc 900 and zinc 50: dark on a light screen, light on a dark one. */
        val DARK = 0xFF18181B.toInt()
        val LIGHT = 0xFFFAFAFA.toInt()
    }
}
