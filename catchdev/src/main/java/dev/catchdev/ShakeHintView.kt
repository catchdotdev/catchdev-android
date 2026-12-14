package dev.catchdev

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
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
 * The "Shake to Report" hint: a small capsule with a phone and three words, in the bottom end
 * corner of the app's own window. Plain Views built in code, so it sits in any activity: a plain
 * one, an AppCompat one, or one whose content is Compose.
 *
 * It is a notice, not a control. It takes no touch: every one goes through to the app's view under
 * it, a bottom bar's last tab, say ([dispatchTouchEvent]). It is never focused, so a keyboard's Tab
 * and a D-pad pass it by. A screen reader says its words once, as it slides in
 * ([announceForAccessibility]), and finds nothing to focus or to double-tap: a double tap on a
 * node that takes no click is a tap at its middle, which would reach the app's view under it. It
 * needs no permission: it is a child of the activity's own root view.
 *
 * The capsule is [CAPSULE_HEIGHT_DP] high, drawn in the middle of a view [VIEW_HEIGHT_DP] high.
 * The text can be replaced by the app: it is the string resource `catchdev_shake_hint`, which an
 * app overrides by giving a string of the same name in its own resources. A text too long for the
 * window ends in an ellipsis.
 */
@SuppressLint("ViewConstructor")
internal class ShakeHintView(context: Context, config: ShakeHintConfig, dark: Boolean) : LinearLayout(context) {
    /** What it was drawn with. Read by the tests. */
    val capsuleColor: Int = config.backgroundColor ?: if (dark) LIGHT else DARK
    val contentColor: Int = config.textColor ?: if (dark) DARK else LIGHT
    val cornerRadiusPx: Float = min(config.cornerRadiusDp, CAPSULE_HEIGHT_DP / 2f) * resources.displayMetrics.density

    private val icon = ImageView(context)
    private var wiggle: ObjectAnimator? = null

    /** How far off its place it starts and ends: its own width and its margin, towards the end edge. */
    private var offScreen = 0f

    init {
        val label = context.getString(R.string.catchdev_shake_hint)
        id = R.id.catchdev_shake_hint
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(VIEW_HEIGHT_DP)
        val capsule = GradientDrawable().apply {
            setColor(capsuleColor)
            cornerRadius = cornerRadiusPx
        }
        val band = dp(VIEW_HEIGHT_DP - CAPSULE_HEIGHT_DP) / 2
        background = InsetDrawable(capsule, 0, band, 0, band)
        setPaddingRelative(dp(12), 0, dp(14), 0) // after the background, which sets a padding of its own
        elevation = dp(4).toFloat() // the shadow follows the capsule: an inset drawable's outline is its content's
        isClickable = false
        isFocusable = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        contentDescription = label
        // Announced, not explored: see the class's comment. The words stay its content description.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO

        icon.setImageResource(R.drawable.catchdev_ic_shake)
        icon.imageTintList = ColorStateList.valueOf(contentColor)
        icon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(icon, LayoutParams(dp(18), dp(18)))

        val text = TextView(context).apply {
            this.text = label
            setTextColor(contentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(text, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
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
            ViewGroup.LayoutParams.WRAP_CONTENT,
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
        measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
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
        // The view is taller than the capsule it draws: the margin is the capsule's.
        val below = bottom + margin - dp(VIEW_HEIGHT_DP - CAPSULE_HEIGHT_DP) / 2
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
        const val CAPSULE_HEIGHT_DP = 40
        const val VIEW_HEIGHT_DP = 48
        const val MARGIN_DP = 16
        const val SLIDE_MS = 250L

        /** The hint's own colours, zinc 900 and zinc 50: dark on a light screen, light on a dark one. */
        val DARK = 0xFF18181B.toInt()
        val LIGHT = 0xFFFAFAFA.toInt()
    }
}
