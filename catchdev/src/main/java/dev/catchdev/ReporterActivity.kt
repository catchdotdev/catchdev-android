package dev.catchdev

import android.annotation.TargetApi
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/**
 * The shake-to-report sheet, rebuilt to the "Shake to report" design: report-type tabs, a
 * description with an auto-derived title, optional severity/area, multiple attachments
 * (screenshot/file) with annotation, an optional contact field, and a sticky Send with
 * sending/success overlays. Debugging context (device, OS, locale, timezone, session,
 * breadcrumbs) is attached silently. Self-contained programmatic Views so it works in any host
 * app on a translucent platform theme.
 */
class ReporterActivity : Activity() {
    private val theme by lazy { ReporterColors.of(this) }

    // iOS renders the reporter in SF Pro at specific weights (.medium = 500, .semibold = 600).
    // Android's system font is Roboto; match the weights. "sans-serif-medium" (Roboto Medium, 500)
    // is available from API 21; a true 600 needs the weighted-Typeface API (API 28+), so below that
    // we fall back to Medium — the closest named family under bold. (The font itself can't match —
    // SF Pro is Apple's; each platform uses its own system face.)
    private val fontMedium: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val fontSemibold: Typeface by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(Typeface.DEFAULT, 600, false)
        } else {
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    /**
     * Reading an attached file and sending the report get **separate** threads.
     *
     * A cloud DocumentsProvider (Drive, OneDrive) streams its bytes on demand, so
     * `openInputStream(uri).readBytes()` can block for a minute on a 20 MB video. On one shared
     * single-thread executor that read sat in front of the user's Send — a modal, un-dismissable
     * "Sending report…" overlay for the whole of it.
     */
    private val fileExecutor = Executors.newSingleThreadExecutor()
    private val sendExecutor = Executors.newSingleThreadExecutor()

    // State
    private var reportType = ReportType.FEEDBACK
    private val drafts = mutableMapOf(ReportType.FEEDBACK to "", ReportType.BUG to "")
    private var severity: Severity? = null
    private var area: String? = null
    private val attachments = mutableListOf<PendingAttachment>()

    /**
     * Attachments whose bytes are still being read off a content provider. Main-thread only.
     *
     * [send] snapshots `attachments` on the main thread, so a file still in flight is simply not
     * in the snapshot — the report would ship WITHOUT the evidence the user just attached, while
     * the strip (under the overlay) happily showed it as attached. So a Send is refused, visibly,
     * until every read has landed, and the strip carries a placeholder card meanwhile.
     */
    private var pendingFileReads = 0

    private val excluded = mutableSetOf<DiagnosticId>()

    /** The screen this reporter was opened on. Kept in the saved state: the reporter that Android makes again names it too. */
    private var screenName: String? = null

    /**
     * The trace that was current when this reporter was asked for, taken with [screenName]. Kept
     * in the saved state, so the reporter that Android makes again in the same process sends it
     * too. A [CatchDev.reset] since takes it away, and so does a new process ([CatchDev.stillHolds]).
     */
    private var trace: ReporterTrace? = null
    private val reportId = java.util.UUID.randomUUID().toString()
    private var originalScreenshot: Bitmap? = null

    /** The screen was meant to be captured and wasn't, so the report goes without a screenshot. */
    private var screenshotMissing = false

    // Views
    private lateinit var rootFrame: FrameLayout
    private lateinit var description: EditText
    private lateinit var severitySection: View
    private val severityButtons = mutableMapOf<Severity, Labelled>()
    private lateinit var areaButton: Button
    private lateinit var attachmentsRow: LinearLayout
    private lateinit var attachmentsScroll: HorizontalScrollView
    private lateinit var screenshotTool: View
    private lateinit var attachTool: View
    private lateinit var attachmentLimitHint: TextView
    private lateinit var contactField: EditText
    private lateinit var tabFeedback: Labelled
    private lateinit var tabBug: Labelled

    private var loading = false

    /**
     * True once the report being sent is in the outbox. From then on this screen may be left:
     * the outbox delivers the report with or without it. Until then it may not, because a send
     * that could not be persisted has only this screen to report a failure to.
     */
    private var canLeaveWhileSending = false

    /** Back is refused while a send is under way and not yet in the outbox (see [canLeaveWhileSending]). */
    private val leavingRefused get() = loading && !canLeaveWhileSending

    /**
     * The same refusal on Android 13 and later, where [onBackPressed] never runs once the host
     * turns on predictive back (`android:enableOnBackInvokedCallback`, and the default for apps
     * that target Android 16). Registered only while leaving is refused or there is a draft to ask
     * about ([leave]), so Back and its system animation work as usual the rest of the time. See [updateBackGuard].
     */
    private var backBlocker: OnBackInvokedCallback? = null

    /** Whether Back comes to the reporter first, instead of closing it with the system's animation. */
    internal val holdsBack: Boolean get() = backBlocker != null

    // Snapshot the global toggle ONCE for this reporter instance, so `buildContent` (which
    // builds the lateinit contactField) and `send` (which reads it) can never disagree if a
    // host flips the flag mid-lifecycle — that mismatch would crash on the uninitialized field.
    private var contactFieldEnabled = false
    // Snapshotted for the same reason: `buildContent` decides whether the Area field exists at
    // all, and `showAreaMenu` fills the wheel. A host mutating the list mid-presentation must
    // not leave a field whose picker has nothing in it.
    private var areas: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AttachmentStaging.opened(reportId)
        originalScreenshot = CatchDev.consumePendingScreenshot()
        screenshotMissing = CatchDev.consumeScreenshotFailed()
        val askedFrom = CatchDev.consumePendingScreenName()
        val asked = CatchDev.consumePendingTrace()
        if (savedInstanceState == null) {
            screenName = askedFrom
            trace = asked
        } else {
            // Made again from its saved state, where the screen and the trace it was opened on
            // are, and nothing is waiting for it: after the app's process ended in the background,
            // with Don't keep activities on, or after a configuration change it doesn't handle.
            screenName = savedInstanceState.getString(SCREEN_NAME)
            trace = ReporterTrace.from(savedInstanceState)
        }
        contactFieldEnabled = CatchDev.isContactFieldEnabled
        areas = CatchDev.areas
        // Before the screen is built, which shows the note when there is no screenshot: a capture
        // that can't be encoded leaves the report without one too.
        originalScreenshot?.let { if (!seedScreenshot(it)) screenshotMissing = true }

        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(theme.bg)
            tag = "catchdev.reporter.root"
        }
        rootFrame.addView(buildContent(), FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(rootFrame)
        layOutEdgeToEdge(rootFrame)

        refreshAttachments()
        refreshForTab()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SCREEN_NAME, screenName)
        // Whether it still goes with the report is decided when the report is sent.
        trace?.saveTo(outState)
    }

    override fun onBackPressed() = leave()

    /**
     * Something the person would lose by leaving: words typed, a file attached, a drawing on the
     * screenshot. Not while an overlay is up: the report is then being sent, or was.
     */
    private val hasDraft: Boolean
        get() = ::rootFrame.isInitialized && rootFrame.findViewWithTag<View>(OVERLAY_TAG) == null &&
            (drafts.values.any { it.isNotBlank() } || pendingFileReads > 0 ||
                attachments.any { it.kind == AttachmentKind.FILE || it.annotated })

    private var discardDialog: AlertDialog? = null

    /**
     * Back and the Close button. With a draft, ask first: until 0.2.4 one Back, or a Back swipe
     * from the edge, threw away what the person had typed.
     */
    private fun leave() {
        if (leavingRefused || isFinishing) return
        if (!hasDraft) {
            finish()
            return
        }
        if (discardDialog?.isShowing == true) return
        discardDialog = dialog()
            .setTitle("Discard this report?")
            .setMessage("It hasn’t been sent.")
            .setNegativeButton("Keep editing", null)
            .setPositiveButton("Discard") { _, _ -> finish() }
            .show()
    }

    /** A dialog in the reporter's own palette: the activity's theme is the light one. */
    private fun dialog(): AlertDialog.Builder =
        AlertDialog.Builder(
            this,
            if (theme.dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert,
        )

    override fun onDestroy() {
        super.onDestroy()
        discardDialog?.dismiss()
        updateBackGuard() // isDestroyed is already true here, so this lets go of the callback
        // Delete the staged files on the send thread, so behind any Send that is still copying
        // them into the outbox.
        val context = applicationContext
        val reporterId = reportId
        sendExecutor.execute { AttachmentStaging.closed(context, reporterId) }
        fileExecutor.shutdown()
        sendExecutor.shutdown()
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long?> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size: Long? = null
        try {
            contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        } catch (e: Exception) {
            // Fall back to the URI-derived name + unknown size.
        }
        return name to size
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * From Android 11 the reporter draws edge to edge and applies the system bars and the
     * keyboard as its own padding, so Send stays above the keyboard and the top bar below the
     * status bar. Android 15 forces edge to edge on every app that targets SDK 35, and then
     * `adjustResize` no longer lifts the content: the keyboard covered Send. Doing it here on
     * every version from 11 keeps one layout whatever the host targets. Below 11 the window
     * still fits the system bars and `adjustResize` handles the keyboard.
     */
    private fun layOutEdgeToEdge(root: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        @Suppress("DEPRECATION") // ignored on Android 16 for apps that target it, which are always edge to edge
        window.setDecorFitsSystemWindows(false)
        @Suppress("DEPRECATION") // ignored from Android 15, where the bars are always clear
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        // Dark status and navigation icons on the light palette, light ones on the dark.
        val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (theme.dark) 0 else lightBars, lightBars)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            WindowInsets.CONSUMED
        }
        root.requestApplyInsets()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(rootFrame.windowToken, 0)
        description.clearFocus()
    }

    // MARK: - Build UI

    private fun buildContent(): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(buildTopBar())
        column.addView(buildTabs())
        val scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        body.addView(buildDescription())
        severitySection = buildSeverity()
        body.addView(severitySection)
        // A host that supplies no areas gets no Area field — an empty picker is worse than none.
        if (areas.isNotEmpty()) body.addView(buildArea())
        body.addView(buildAttachments())
        if (contactFieldEnabled) body.addView(buildContact())
        scroll.addView(body)
        column.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        column.addView(buildFooter())
        return column
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Less right padding than left: the close glyph is centred in a 36dp touch target, so
            // its own inset already carries most of the trailing gap — a full 16dp here left the X
            // floating too far from the edge, out of line with the 16dp title inset.
            setPadding(dp(16), dp(14), dp(9), dp(10))
        }
        val title = TextView(this).apply {
            text = "Send report"
            setTextColor(theme.text)
            textSize = 17f
            typeface = fontSemibold
        }
        // A crisp vector X (not the "✕" glyph, whose weight/size drift with the host font),
        // centred in a 36dp square so the tap target is comfortable and the glyph lands ~16dp
        // from the edge — mirroring the title's leading inset.
        val close = ImageView(this).apply {
            setImageDrawable(iconDrawable(R.drawable.catchdev_ic_close))
            imageTintList = ColorStateList.valueOf(theme.textMuted)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(7), dp(7), dp(7), dp(7))
            tag = "catchdev.reporter.cancel"
            contentDescription = "Close"
            isClickable = true
            isFocusable = true
            setOnClickListener { if (!loading) leave() }
        }
        bar.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        bar.addView(close, LinearLayout.LayoutParams(dp(36), dp(36)))
        return bar
    }

    private fun buildTabs(): View {
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(theme.mutedBg, 11f)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            val lp = LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(16), 0, dp(16), dp(8)) }
            layoutParams = lp
        }
        tabFeedback = tabButton("Feedback", R.drawable.catchdev_ic_feedback) { switchTab(ReportType.FEEDBACK) }
        tabBug = tabButton("Bug report", R.drawable.catchdev_ic_bug) { switchTab(ReportType.BUG) }
        // dp(40), not dp(36): the shorter cell clipped the g/p descenders of "Bug report".
        tabs.addView(tabFeedback.view, LinearLayout.LayoutParams(0, dp(40), 1f))
        tabs.addView(tabBug.view, LinearLayout.LayoutParams(0, dp(40), 1f))
        return tabs
    }

    private fun tabButton(label: String, iconRes: Int, onClick: () -> Unit): Labelled {
        // The icon sits immediately left of the label as a centred group — a compound drawable
        // would pin it to the tab's far edge and centre the text alone, stranding the glyph.
        val l = labelled(iconDrawable(iconRes), 16, label, theme.textMuted, tintIcon = true, gapDp = 7, vertical = false)
        l.label.textSize = 14f
        l.label.typeface = fontMedium
        l.view.apply {
            isClickable = true
            isFocusable = true
            tag = "catchdev.reporter.tab.${if (label.startsWith("Bug")) "bug" else "feedback"}"
            setOnClickListener { onClick() }
        }
        return l
    }

    private fun buildDescription(): View {
        val box = FrameLayout(this).apply { background = bordered(theme.fieldBg, theme.border, 13f) }
        description = EditText(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(theme.text)
            setHintTextColor(theme.textFaint)
            textSize = 16f
            gravity = Gravity.TOP
            minHeight = dp(120)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            tag = "catchdev.reporter.message"
            contentDescription = "Description"
            // The backend refuses a longer message with a 400, and the report would be deleted.
            filters = arrayOf(InputFilter.LengthFilter(FeedbackReport.MAX_MESSAGE_LENGTH))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    drafts[reportType] = s?.toString() ?: ""
                    updateBackGuard()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        box.addView(description, FrameLayout.LayoutParams(MATCH, WRAP))
        return section("", box)
    }

    private fun buildSeverity(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((sev, label) in listOf(Severity.BLOCKS to "Blocks me", Severity.ANNOYING to "Annoying", Severity.MINOR to "Minor")) {
            // Colour dot immediately left of the label, matching iOS's `circle.fill` — grouped and
            // centred, not pinned to the chip edge.
            val l = labelled(dot(theme.severityTone(sev).first, 8), 8, label, theme.textSoft, tintIcon = false, gapDp = 7, vertical = false)
            l.label.textSize = 13f
            l.label.typeface = fontMedium
            l.view.apply {
                isClickable = true
                isFocusable = true
                tag = "catchdev.reporter.severity.${sev.wire}"
                setOnClickListener { selectSeverity(sev) }
            }
            severityButtons[sev] = l
            row.addView(l.view, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
        renderSeverity()
        return section("How bad is this?", row, optional = true)
    }

    private fun buildArea(): View {
        areaButton = flatButton().apply {
            text = "Choose an area"
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setTextColor(theme.textFaint)
            background = bordered(theme.fieldBg, theme.border, 12f)
            // Chevron pinned to the trailing edge (as on iOS). The label is START-gravity, so the
            // trailing drawable sits at the far right regardless of text length.
            setCompoundDrawablesRelative(null, null, icon(R.drawable.catchdev_ic_chevron_down, 18, theme.textMuted), null)
            tag = "catchdev.reporter.area"
            setOnClickListener { showAreaMenu() }
        }
        return section("Area", areaButton, optional = true)
    }

    private fun buildAttachments(): View {
        attachmentsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
        }
        attachmentsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        attachmentsScroll.addView(attachmentsRow)

        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        screenshotTool = toolButton("Screenshot", R.drawable.catchdev_ic_camera, "catchdev.reporter.tool.screenshot") { annotatePrimaryScreenshot() }
        attachTool = toolButton("Attach", R.drawable.catchdev_ic_attach, "catchdev.reporter.tool.attach") { pickFile() }
        // No Record tool: screen recording on Android needs MediaProjection and a foreground
        // service, which the SDK doesn't have. A tool that could only say "coming soon" was a
        // button that did nothing in the host's app.
        val cards = listOf(screenshotTool, attachTool)
        // Equal-width cards, gap only BETWEEN them — so the row's outer edges line up with the
        // description/area fields above (a per-card side margin insets the outer cards, and the
        // row stops aligning with everything else in the sheet).
        cards.forEachIndexed { i, card ->
            tools.addView(card, LinearLayout.LayoutParams(0, dp(60), 1f).apply { if (i > 0) marginStart = dp(10) })
        }

        // Shown once the report holds AttachmentCap.MAX attachments and the tools that add more
        // are disabled (see applyAttachmentLimit).
        attachmentLimitHint = TextView(this).apply {
            text = AttachmentCap.LIMIT_HINT
            setTextColor(theme.textMuted)
            textSize = 12.5f
            visibility = View.GONE
            tag = "catchdev.reporter.attachments.limit"
            setPadding(0, dp(8), 0, 0)
        }

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Where the screenshot would be. Without this the report went without one and nothing
        // said so: a secure screen, or a capture that failed.
        if (screenshotMissing) {
            col.addView(TextView(this).apply {
                text = "The screen couldn’t be captured, so no screenshot is attached."
                setTextColor(theme.textMuted)
                textSize = 12.5f
                tag = "catchdev.reporter.screenshot.missing"
                setPadding(0, 0, 0, dp(4))
            })
        }
        col.addView(attachmentsScroll)
        col.addView(tools.also { it.setPadding(0, dp(8), 0, 0) })
        col.addView(attachmentLimitHint)
        return section("Add more", col, optional = true)
    }

    private fun toolButton(label: String, iconRes: Int, tagId: String, onClick: () -> Unit): View {
        // Icon stacked snugly above the label, centred as a group — matching iOS's short, wide
        // tool cards (textSoft tint + 11.5sp medium label, as on iOS; the lighter look there comes
        // from the outline icon, not a lighter colour). Caller sets the layout params.
        val l = labelled(iconDrawable(iconRes), 20, label, theme.textSoft, tintIcon = true, gapDp = 5, vertical = true)
        l.label.textSize = 11.5f
        l.label.typeface = fontMedium
        return l.view.apply {
            background = bordered(theme.elevated, theme.border, 13f)
            isClickable = true
            isFocusable = true
            tag = tagId
            setOnClickListener { onClick() }
        }
    }

    private fun buildContact(): View {
        contactField = EditText(this).apply {
            hint = "you@email.com"
            // A variation means nothing without its class: alone it asks the keyboard for no
            // kind of text at all, and the email keyboard (with its @) may not appear.
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setTextColor(theme.text)
            setHintTextColor(theme.textFaint)
            textSize = 15f
            background = bordered(theme.fieldBg, theme.border, 12f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            tag = "catchdev.reporter.contact"
        }
        return section("Contact email", contactField, optional = true)
    }

    private fun buildFooter(): View {
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.bg)
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        // Paper-plane immediately left of the centred label (iOS's `paperplane.fill`) — a compound
        // drawable would strand the glyph at the far-left edge while the text stayed centred.
        val sendControl = labelled(iconDrawable(R.drawable.catchdev_ic_send), 17, "Send report", theme.actionFg, tintIcon = true, gapDp = 9, vertical = false)
        sendControl.label.apply { textSize = 15.5f; typeface = fontSemibold }
        sendControl.view.apply {
            background = rounded(theme.actionBg, 14f)
            isClickable = true
            isFocusable = true
            tag = "catchdev.reporter.send"
            setOnClickListener { send() }
        }
        footer.addView(sendControl.view, LinearLayout.LayoutParams(MATCH, dp(52)))
        return footer
    }

    // MARK: - State

    private fun switchTab(type: ReportType) {
        drafts[reportType] = description.text.toString()
        reportType = type
        refreshForTab()
    }

    private fun refreshForTab() {
        description.setText(drafts[reportType])
        description.hint = if (reportType == ReportType.BUG) "What happened? What did you expect?" else "What would make this better?"
        severitySection.visibility = if (reportType == ReportType.BUG) View.VISIBLE else View.GONE
        styleTab(tabFeedback, reportType == ReportType.FEEDBACK)
        styleTab(tabBug, reportType == ReportType.BUG)
    }

    private fun styleTab(tab: Labelled, selected: Boolean) {
        val fg = if (selected) theme.text else theme.textMuted
        tab.view.background = if (selected) rounded(theme.bg, 8f) else null
        tab.label.setTextColor(fg)
        // Keep the leading icon's tint in step with the label.
        tab.icon.imageTintList = ColorStateList.valueOf(fg)
    }

    private fun selectSeverity(sev: Severity) {
        severity = sev
        renderSeverity()
    }

    private fun renderSeverity() {
        for ((sev, l) in severityButtons) {
            val (tone, bg) = theme.severityTone(sev)
            val on = sev == severity
            l.view.background = bordered(if (on) bg else theme.elevated, if (on) tone else theme.border, 999f)
            l.label.setTextColor(if (on) tone else theme.textSoft)
        }
    }

    /**
     * Bottom-anchored area selector: a [NumberPicker] wheel with a Cancel/Done bar — the twin of
     * the iOS `UIPickerView` sheet. Replaces the `PopupMenu`, which floated over the Area field
     * it belonged to. Plain Views on a bottom-gravity [Dialog], so the SDK stays free of the
     * Material bottom-sheet dependency.
     *
     * A wheel always has a value under the indicator, so "no area" has to be an explicit row:
     * index 0 is a synthetic [NONE_AREA]. Selection commits on **Done**; Cancel leaves the
     * previous value untouched.
     */
    private fun showAreaMenu() {
        // rows[0] is the synthetic None, so a real area is rows[value] for value > 0.
        val rows = listOf(NONE_AREA) + areas
        val dialog = Dialog(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(theme.bg, 20f)
        }

        // NumberPicker paints its rows from the colours of the theme of the Context it is
        // constructed with — the reporter Activity's, which is always Theme.Material.LIGHT — and
        // NOT from [ReporterColors]. There is no public text-colour setter before API 29 either
        // (`android:textColor` landed in Q), so on a dark sheet the wheel came out near-black on
        // near-black: unreadable. Hand it a Context carrying the matching PLATFORM theme and it
        // inherits the right row/divider colours on every API level — no hidden-API reflection
        // into `mSelectorWheelPaint`, no new dependency.
        val wheelContext = ContextThemeWrapper(
            this,
            if (theme.dark) android.R.style.Theme_Material else android.R.style.Theme_Material_Light,
        )
        val wheel = NumberPicker(wheelContext).apply {
            minValue = 0
            maxValue = rows.size - 1
            displayedValues = rows.toTypedArray()
            wrapSelectorWheel = false
            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS // no keyboard entry
            value = area?.let { rows.indexOf(it).takeIf { i -> i > 0 } } ?: 0
            tag = "catchdev.reporter.area.wheel"
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        fun barButton(label: String, id: String, bold: Boolean, onClick: () -> Unit) = flatButton().apply {
            text = label
            textSize = 16f
            background = null
            if (bold) typeface = fontSemibold
            setTextColor(if (bold) theme.text else theme.textMuted)
            tag = id
            setOnClickListener { onClick() }
        }
        bar.addView(barButton("Cancel", "catchdev.reporter.area.cancel", bold = false) { dialog.dismiss() })
        bar.addView(
            TextView(this).apply {
                text = "Area"
                textSize = 16f
                typeface = fontSemibold
                setTextColor(theme.text)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(0, WRAP, 1f), // spacer: pushes Done to the trailing edge
        )
        bar.addView(
            barButton("Done", "catchdev.reporter.area.done", bold = true) {
                // Row 0 is None -> clear the area.
                selectArea(if (wheel.value == 0) null else rows[wheel.value])
                dialog.dismiss()
            },
        )

        col.addView(bar)
        col.addView(View(this).apply { setBackgroundColor(theme.borderSoft) }, LinearLayout.LayoutParams(MATCH, dp(1)))
        col.addView(wheel, LinearLayout.LayoutParams(MATCH, WRAP).apply { gravity = Gravity.CENTER })

        dialog.setContentView(col)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(MATCH, WRAP)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
    }

    private fun selectArea(value: String?) {
        area = value
        areaButton.text = value ?: "Choose an area"
        areaButton.setTextColor(if (value == null) theme.textFaint else theme.text)
    }

    // MARK: - Attachments

    /** Attach the screen captured on open. False when it can't be encoded: then nothing is attached. */
    private fun seedScreenshot(bitmap: Bitmap): Boolean {
        val jpeg = encodeJpeg(bitmap) ?: return false
        attachments.add(PendingAttachment(AttachmentKind.SCREENSHOT, jpeg, "image/jpeg", "screenshot.jpg", thumbnail = bitmap))
        return true
    }

    private fun refreshAttachments() {
        updateBackGuard() // a file or a drawing is a draft
        attachmentsRow.removeAllViews()
        val empty = attachments.isEmpty() && pendingFileReads == 0
        attachmentsScroll.visibility = if (empty) View.GONE else View.VISIBLE
        attachments.forEachIndexed { index, attachment -> attachmentsRow.addView(thumbnail(attachment, index)) }
        // A file being streamed off a cloud provider can take a minute. Say so, rather than
        // leaving the strip looking as if the tap did nothing.
        repeat(pendingFileReads) { index -> attachmentsRow.addView(loadingCard(index)) }
        applyAttachmentLimit()
    }

    /** Files still being read count too: each one becomes an attachment when it lands. */
    private fun attachmentCount() = attachments.size + pendingFileReads

    private fun attachmentsFull() = attachmentCount() >= AttachmentCap.MAX

    /** At the backend's limit, disable the tools that would add another attachment, and say why. */
    private fun applyAttachmentLimit() {
        val tools = AttachmentCap.tools(attachmentCount(), attachments.any { it.kind == AttachmentKind.SCREENSHOT })
        setToolEnabled(screenshotTool, tools.screenshot)
        setToolEnabled(attachTool, tools.attach)
        attachmentLimitHint.visibility = if (tools.limitReached) View.VISIBLE else View.GONE
    }

    private fun setToolEnabled(tool: View, enabled: Boolean) {
        tool.isEnabled = enabled
        tool.alpha = if (enabled) 1f else 0.4f
    }

    /** Placeholder for an attachment whose bytes are still being read (see [pendingFileReads]). */
    private fun loadingCard(index: Int): View {
        val card = FrameLayout(this).apply {
            background = bordered(theme.mutedBg, theme.border, 12f)
            tag = "catchdev.reporter.attachment.loading.$index"
            layoutParams = LinearLayout.LayoutParams(dp(74), dp(98)).apply { setMargins(0, 0, dp(10), 0) }
        }
        card.addView(
            TextView(this).apply {
                text = "Loading…"
                setTextColor(theme.textMuted)
                textSize = 11f
                gravity = Gravity.CENTER
            },
            FrameLayout.LayoutParams(MATCH, MATCH),
        )
        return card
    }

    private fun thumbnail(attachment: PendingAttachment, index: Int): View {
        val card = FrameLayout(this).apply {
            background = rounded(theme.mutedBg, 12f)
            // Without a border a light screenshot is indistinguishable from the sheet behind it —
            // the thumbnail reads as floating in space. It has to be the FOREGROUND, not the
            // background: Android draws a View's background *under* its children, so a border on
            // the background would be painted over by the screenshot ImageView. (iOS gets this
            // for free — CALayer renders its border above its sublayers.)
            foreground = bordered(Color.TRANSPARENT, theme.border, 12f)
            // ...and a drawable's rounded corners do NOT clip the View's children: the screenshot
            // ImageView kept its square corners and poked out past the rounded border at each
            // corner. A ViewOutlineProvider + clipToOutline is what actually clips a child (the
            // equivalent of iOS's `layer.masksToBounds`), and it must match the border's radius.
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                }
            }
            clipToOutline = true
            tag = "catchdev.reporter.attachment.$index"
            layoutParams = LinearLayout.LayoutParams(dp(74), dp(98)).apply { setMargins(0, 0, dp(10), 0) }
        }
        when (attachment.kind) {
            AttachmentKind.SCREENSHOT -> {
                val img = ImageView(this).apply {
                    setImageBitmap(attachment.thumbnail)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setOnClickListener { annotateAttachment(attachment.id) }
                }
                card.addView(img, FrameLayout.LayoutParams(MATCH, MATCH))
            }
            // The Android reporter can't record the screen, so no recording reaches this strip;
            // one that ever did would show as a file.
            AttachmentKind.FILE, AttachmentKind.RECORDING -> {
                val name = TextView(this).apply {
                    text = attachment.filename ?: "file"
                    setTextColor(theme.text)
                    textSize = 11f
                    maxLines = 2
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                card.addView(name, FrameLayout.LayoutParams(MATCH, MATCH))
            }
        }
        val remove = cornerButton("✕", "catchdev.reporter.attachment.remove.$index", "Remove attachment") {
            removeAttachment(attachment.id)
        }
        card.addView(remove, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(4), dp(4), 0) })

        // Mark up a screenshot that is already attached. Tapping the image itself also works, but
        // nothing advertises that — mirror the remove button in the opposite corner so the action
        // is where the eye already looks.
        if (attachment.kind == AttachmentKind.SCREENSHOT) {
            val edit = cornerButton("✎", "catchdev.reporter.attachment.edit.$index", "Annotate screenshot") {
                annotateAttachment(attachment.id)
            }
            card.addView(
                edit,
                FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.START)
                    .apply { setMargins(dp(4), dp(4), 0, 0) },
            )
        }
        return card
    }

    /**
     * A small circular action pinned to a thumbnail's corner (annotate, remove).
     *
     * Built on [TextView], not [Button]: a Button carries default padding plus a 64x48dp
     * minWidth/minHeight, which inside a 22dp box squeezes the glyph out entirely and leaves an
     * empty dark circle. (That is exactly what the remove "✕" looked like on device.)
     */
    private fun cornerButton(glyph: String, id: String, description: String, onClick: () -> Unit) =
        TextView(this).apply {
            text = glyph
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            background = rounded(Color.parseColor("#b3000000"), 11f)
            tag = id
            contentDescription = description
            isClickable = true
            setOnClickListener { onClick() }
        }

    /**
     * The Screenshot tool. Marks up the attached screenshot — or, when the user has REMOVED it,
     * the screen we captured on open, in which case Done re-adds it as a fresh attachment (see
     * [onActivityResult]). Doing nothing with the result would silently throw away the markup the
     * user just drew, which is what it used to do.
     */
    private fun annotatePrimaryScreenshot() {
        val attached = attachments.firstOrNull { it.kind == AttachmentKind.SCREENSHOT }
        val shot = attached?.thumbnail ?: originalScreenshot ?: return
        AnnotateBridge.input = shot
        annotatingId = attached?.id // null ⇒ nothing to mutate; the result is re-added instead
        startActivityForResult(Intent(this, AnnotateActivity::class.java), REQ_ANNOTATE)
    }

    private fun annotateAttachment(id: String) {
        val attachment = attachments.firstOrNull { it.id == id && it.kind == AttachmentKind.SCREENSHOT } ?: return
        AnnotateBridge.input = attachment.thumbnail
        annotatingId = id
        startActivityForResult(Intent(this, AnnotateActivity::class.java), REQ_ANNOTATE)
    }

    private var annotatingId: String? = null

    private fun removeAttachment(id: String) {
        attachments.filter { it.id == id }.forEach { it.file?.delete() }
        attachments.removeAll { it.id == id }
        refreshAttachments()
    }

    private fun pickFile() {
        if (attachmentsFull()) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_FILE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_ANNOTATE -> if (resultCode == RESULT_OK) {
                val flattened = AnnotateBridge.output
                AnnotateBridge.output = null
                val annotated = annotatingId
                annotatingId = null
                if (flattened != null) {
                    val target = attachments.firstOrNull { it.id == annotated }
                        ?: attachments.firstOrNull { it.kind == AttachmentKind.SCREENSHOT }
                    val bytes = encodeJpeg(flattened)
                    when {
                        target != null -> {
                            bytes?.let { target.data = it }
                            target.thumbnail = flattened
                            target.annotated = true
                        }
                        // The tool is disabled at the limit when it would add, so this can only
                        // happen if the count changed under it; never exceed the cap.
                        attachments.size >= AttachmentCap.MAX -> toast(AttachmentCap.LIMIT_HINT)
                        // The screenshot had been REMOVED before the Screenshot tool was tapped, so
                        // there is nothing to mutate. Re-add it (the iOS twin re-seeds the same
                        // way): Done must never discard the markup the user just drew.
                        bytes != null ->
                            attachments.add(
                                PendingAttachment(
                                    kind = AttachmentKind.SCREENSHOT,
                                    data = bytes,
                                    contentType = "image/jpeg",
                                    filename = "screenshot.jpg",
                                    annotated = true,
                                    thumbnail = flattened,
                                ),
                            )
                    }
                    refreshAttachments()
                }
            }
            REQ_FILE -> if (resultCode == RESULT_OK) {
                val uri = data?.data ?: return
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                // The read is in flight from here until the completion below runs — Send is
                // refused for that whole window, so the file can never be left out of the report.
                pendingFileReads += 1
                refreshAttachments() // show a placeholder card straight away
                // Copy on the file thread (never the main thread: an ANR; never the send thread:
                // it would block the user's Send), and guard against unreadable/removed files.
                fileExecutor.execute {
                    val (name, size) = queryFileMeta(uri)
                    val (staged, tooLarge) = stage(uri, size)
                    // Nothing in it to send. The backend refuses an upload of 0 bytes, and the
                    // outbox would keep asking for a week before giving up. Judged by the bytes
                    // that arrived, not the size the provider declared.
                    val empty = staged != null && staged.length() == 0L
                    if (empty) staged?.delete()
                    runOnUiThread {
                        // Decrement FIRST and unconditionally: a read that failed must still
                        // release the Send gate, or the reporter is stuck refusing to send.
                        pendingFileReads = (pendingFileReads - 1).coerceAtLeast(0)
                        if (isFinishing || isDestroyed) {
                            staged?.delete()
                            return@runOnUiThread
                        }
                        when {
                            tooLarge -> toast("That file is too large (max 25 MB).")
                            empty -> toast("That file is empty.")
                            staged == null -> toast("Couldn’t read that file.")
                            attachments.size >= AttachmentCap.MAX -> {
                                staged.delete()
                                toast(AttachmentCap.LIMIT_HINT)
                            }
                            else -> attachments.add(PendingAttachment(AttachmentKind.FILE, ByteArray(0), mime, name, file = staged))
                        }
                        refreshAttachments()
                    }
                }
            }
        }
    }

    /**
     * Copy a picked document into this reporter's staging folder — straight to disk through a
     * small buffer, never into memory: ten 25 MB attachments would not fit in the heap.
     *
     * Returns the staged file; or `null to true` when it is over the size limit; or
     * `null to false` when it could not be read.
     */
    private fun stage(uri: Uri, declaredSize: Long?): Pair<File?, Boolean> {
        // The provider already declared it too large: don't open it at all.
        if (declaredSize != null && declaredSize > MAX_FILE_BYTES) return null to true
        return try {
            val target = AttachmentStaging.newFile(this, reportId)
            // The copy enforces the limit itself: a provider that reports no SIZE (or lies) — the
            // streaming cloud provider the file thread exists for is exactly that case — is cut
            // off there instead of filling the disk.
            when (contentResolver.openInputStream(uri)?.use { AttachmentStaging.copyCapped(it, target, MAX_FILE_BYTES.toLong()) }) {
                true -> target to false
                false -> null to true
                null -> null to false
            }
        } catch (e: Throwable) {
            null to false // unreadable, removed, or no room on disk
        }
    }

    // MARK: - Send

    private fun send() {
        if (loading) return // already sending — the overlay is up
        val message = description.text.toString().trim()
        if (message.isEmpty()) {
            description.error = "Add a description"
            description.requestFocus()
            return
        }
        // A file still streaming off its provider is not in `attachments` yet, so sending now
        // would ship the report without the evidence the user just attached — silently, since the
        // overlay hides the strip. Refuse, visibly, and let them tap Send again in a moment.
        if (pendingFileReads > 0) {
            toast("Still adding your file — one moment.")
            return
        }
        setLoading(true)
        // Drop the keyboard so it doesn't sit over the sending/outcome overlay (the EditText keeps
        // focus otherwise, and the IME stays up behind the full-cover overlay).
        hideKeyboard()
        // Snapshot the attachments on the main thread (annotation mutates them there), then
        // hand them to submit(), which persists report + bytes to the outbox BEFORE any network
        // call. Offline is therefore a durable "queued", not a failure.
        val blobs = attachments.map { it.toBlob() }
        val contact = if (contactFieldEnabled) contactField.text.toString() else null
        val type = reportType
        val sev = if (type == ReportType.BUG) severity else null
        val chosenArea = area
        val excludedSnapshot = excluded.toSet()
        val name = screenName
        val openedIn = trace
        val id = reportId

        // CatchDev keeps the callback below until the delivery ends, minutes after the user may
        // have tapped Close. It reaches this screen only through a weak reference (the code here
        // reads no member, so it captures no `this`): a closed reporter, its views and its
        // full-size screenshots, can be collected while the delivery carries on.
        val screen = WeakReference(this)
        sendExecutor.execute {
            val saved = CatchDev.submit(
                message = message, type = type, severity = sev, area = chosenArea,
                contactEmail = contact, attachments = blobs, screenName = name, trace = openedIn,
                excluded = excludedSnapshot, reportId = id,
            ) { outcome -> screen.get()?.showSendOutcome(outcome) }
            if (saved) screen.get()?.let { it.runOnUiThread { it.offerToLeaveWhileSending() } }
        }
    }

    /** How the send ended, from the delivery thread. Nothing happens once this screen is closing or gone. */
    private fun showSendOutcome(outcome: OutboxDelivery.Outcome) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            when (outcome) {
                is OutboxDelivery.Outcome.Delivered ->
                    showSuccess(outcome.feedbackId.ifEmpty { reportId })
                // The report landed; the outbox keeps retrying its attachments.
                is OutboxDelivery.Outcome.AttachmentsPending ->
                    showSuccess(outcome.feedbackId.ifEmpty { reportId })
                OutboxDelivery.Outcome.Queued -> showQueued()
                is OutboxDelivery.Outcome.Rejected -> {
                    setLoading(false)
                    presentError(outcome.error)
                }
            }
        }
    }

    private fun setLoading(value: Boolean) {
        loading = value
        canLeaveWhileSending = false
        if (value) showSendingOverlay() else removeOverlay()
        updateBackGuard()
    }

    /** Hold or release the predictive-back refusal to match [leavingRefused]; see [backBlocker]. */
    private fun updateBackGuard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            blockBack((leavingRefused || hasDraft) && !isFinishing && !isDestroyed)
        }
    }

    @TargetApi(Build.VERSION_CODES.TIRAMISU) // called only from updateBackGuard's version check
    private fun blockBack(block: Boolean) {
        val registered = backBlocker
        if (block && registered == null) {
            // While a send is under way this does nothing, which is the point: Back is swallowed.
            // With a draft it asks before leaving. An app that hasn't opted in to predictive back
            // has the platform log a warning and ignore this; onBackPressed does the same for it.
            val callback = OnBackInvokedCallback { leave() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            backBlocker = callback
        } else if (!block && registered != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(registered)
            backBlocker = null
        }
    }

    /**
     * The report is in the outbox, which delivers it whether or not this screen stays open — so
     * stop holding the user here. An upload can take minutes on a weak link.
     */
    private fun offerToLeaveWhileSending() {
        if (!loading || isFinishing || isDestroyed) return // the outcome got here first
        canLeaveWhileSending = true
        updateBackGuard()
        for (tag in listOf(SENDING_HINT_TAG, SENDING_CLOSE_TAG)) {
            rootFrame.findViewWithTag<View>(tag)?.visibility = View.VISIBLE
        }
    }

    private fun showSendingOverlay() {
        removeOverlay()
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(theme.bg)
            isClickable = true
            tag = OVERLAY_TAG
            setPadding(dp(40), dp(40), dp(40), dp(40))
        }
        // Explicit WRAP widths: a vertical LinearLayout hands its children MATCH_PARENT, which
        // leaves a TextView's text at the left edge whatever the parent's gravity says.
        fun centred(marginTopDp: Int) = LinearLayout.LayoutParams(WRAP, WRAP).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(marginTopDp)
        }
        overlay.addView(ProgressBar(this), centred(0))
        overlay.addView(TextView(this).apply {
            text = "Sending report…"
            setTextColor(theme.text)
            textSize = 18f
            typeface = fontSemibold
            gravity = Gravity.CENTER
            tag = "catchdev.reporter.sending"
        }, centred(16))
        // The way out, shown once the report is in the outbox (offerToLeaveWhileSending). Both
        // are laid out from the start, invisible, so nothing jumps when they appear.
        overlay.addView(TextView(this).apply {
            text = "Your report is saved. You can close this screen and it will keep sending."
            setTextColor(theme.textMuted)
            textSize = 13.5f
            gravity = Gravity.CENTER
            visibility = View.INVISIBLE
            tag = SENDING_HINT_TAG
        }, centred(6))
        overlay.addView(flatButton().apply {
            text = "Close"
            setTextColor(theme.text)
            textSize = 15f
            typeface = fontSemibold
            background = bordered(theme.elevated, theme.border, 14f)
            visibility = View.INVISIBLE
            tag = SENDING_CLOSE_TAG
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(200), dp(46)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(26) })
        rootFrame.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun showSuccess(id: String) =
        showOutcome(
            title = "Report sent",
            subtitle = if (reportType == ReportType.BUG) {
                "Thanks — the team can see exactly what happened."
            } else {
                "Thanks for helping make this better."
            },
            idText = id,
            queued = false,
            tag = "catchdev.reporter.success",
            doneTag = "catchdev.reporter.success.done",
        )

    /**
     * The report is durably on disk but not delivered yet. That's a SUCCESS from the user's point
     * of view — the SDK sends it on reconnect — so it gets the success overlay, never the
     * "Couldn't send report" error. The queued outcome covers two cases: the device is offline, or
     * the device is online but the server was momentarily unreachable (5xx / 429). Tell them apart
     * by the device's connectivity right now, so we don't claim "you're offline" to someone who
     * isn't (the copy is the only difference; both retry automatically).
     */
    private fun showQueued() =
        showOutcome(
            title = "Saved for later",
            subtitle = if (isOffline()) {
                "You’re offline — we’ll send it when you’re back online."
            } else {
                "We couldn’t reach the server just now — we’ll retry automatically."
            },
            idText = reportId,
            queued = true,
            tag = "catchdev.reporter.queued",
            doneTag = "catchdev.reporter.queued.done",
        )

    /** Whether the device currently has no internet-capable network (best-effort; assumes online
     *  if connectivity can't be read, so we never wrongly tell an online user they're offline). */
    private fun isOffline(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return try {
            val network = cm.activeNetwork ?: return true
            val caps = cm.getNetworkCapabilities(network) ?: return true
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: SecurityException) {
            // The host removed ACCESS_NETWORK_STATE, which the SDK supports (queued reports then
            // go out on the next start()). Unknown, which isn't offline.
            false
        }
    }

    /**
     * Success/queued overlay, laid out to match the iOS `SuccessOverlayView`: a circular
     * accent-tinted icon badge (check when sent, history-clock when queued offline), a semibold
     * title, a muted centred subtitle, the report id in a monospace pill, and a Done button.
     */
    private fun showOutcome(
        title: String,
        subtitle: String,
        idText: String,
        queued: Boolean,
        tag: String,
        doneTag: String,
    ) {
        removeOverlay()
        loading = false
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(theme.bg)
            isClickable = true
            this.tag = OVERLAY_TAG
            setPadding(dp(40), dp(40), dp(40), dp(40))
        }

        // A vertical LinearLayout hands its children MATCH_PARENT width by default, so a plain
        // TextView lands left-aligned even under gravity=CENTER. Every text row therefore gets an
        // explicit WRAP width so the parent's centre gravity actually centres it.
        fun centred(marginTopDp: Int) = LinearLayout.LayoutParams(WRAP, WRAP).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(marginTopDp)
        }

        // 64dp circular badge, accent-tinted background + accent glyph (iOS's checkWrap).
        val badge = FrameLayout(this).apply { background = rounded(theme.bugAccentBg, 999f) }
        badge.addView(
            ImageView(this).apply {
                setImageDrawable(iconDrawable(if (queued) R.drawable.catchdev_ic_history else R.drawable.catchdev_ic_check))
                imageTintList = ColorStateList.valueOf(theme.bugAccent)
                scaleType = ImageView.ScaleType.FIT_CENTER
                this.tag = tag // the overlay's identity marker (Espresso finds it)
            },
            FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER),
        )
        overlay.addView(badge, LinearLayout.LayoutParams(dp(64), dp(64)).apply { gravity = Gravity.CENTER_HORIZONTAL })

        overlay.addView(TextView(this).apply {
            text = title
            setTextColor(theme.text)
            textSize = 18f
            typeface = fontSemibold
            gravity = Gravity.CENTER
        }, centred(18))

        overlay.addView(TextView(this).apply {
            text = subtitle
            setTextColor(theme.textMuted)
            textSize = 13.5f
            gravity = Gravity.CENTER
        }, centred(6))

        overlay.addView(TextView(this).apply {
            text = idText
            setTextColor(theme.textMuted)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            background = rounded(theme.mutedBg, 8f)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            gravity = Gravity.CENTER
        }, centred(18))

        overlay.addView(flatButton().apply {
            text = "Done"
            setTextColor(theme.actionFg)
            textSize = 15f
            typeface = fontSemibold
            background = rounded(theme.actionBg, 14f)
            this.tag = doneTag
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(200), dp(46)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(26) })

        rootFrame.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
        updateBackGuard() // the outcome is up: nothing is a draft now, and nothing refuses Back
    }

    private fun removeOverlay() {
        rootFrame.findViewWithTag<View>(OVERLAY_TAG)?.let { rootFrame.removeView(it) }
    }

    private fun presentError(error: Throwable) {
        if (isFinishing || isDestroyed) return
        // Only without a durable outbox: the report landed but its attachments didn't, and
        // there is nothing on disk to retry from. Send again re-sends under the same report id.
        if (error is CatchDevAttachmentsNotDelivered) {
            dialog()
                .setTitle("Couldn’t upload attachments")
                .setMessage("Your report was sent, but its attachments weren’t. Tap Send to try again.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val message = when {
            error is CatchDevError.Transport -> "Couldn’t reach the server. Check your connection and try again."
            error is CatchDevError.Server && (error.status == 401 || error.status == 403) ->
                "Feedback isn’t set up correctly for this app. Please contact the developer."
            else -> "Something went wrong. Please try again."
        }
        dialog().setTitle("Couldn’t send report").setMessage(message).setPositiveButton("OK", null).show()
    }

    // MARK: - Helpers

    private fun encodeJpeg(bitmap: Bitmap): ByteArray? =
        ByteArrayOutputStream().use {
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it)) it.toByteArray() else null
        }

    private fun section(label: String, content: View, optional: Boolean = false): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(9), 0, dp(9))
        }
        if (label.isNotEmpty()) {
            // Label at the leading edge, "optional" at the trailing edge (as on iOS). A FrameLayout
            // with gravity-positioned children — NOT a horizontal LinearLayout with a weighted
            // spacer: a weighted child measured under this ScrollView's unbounded (fillViewport)
            // height spec explodes the layout and swallows every sibling below it.
            val header = FrameLayout(this).apply { setPadding(0, 0, 0, dp(9)) }
            header.addView(TextView(this).apply {
                text = label
                setTextColor(theme.textMuted)
                textSize = 12f
                typeface = fontSemibold
            }, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.START or Gravity.CENTER_VERTICAL))
            if (optional) {
                header.addView(TextView(this).apply {
                    text = "optional"
                    setTextColor(theme.textFaint)
                    textSize = 12f
                }, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.END or Gravity.CENTER_VERTICAL))
            }
            col.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        col.addView(content)
        return col
    }

    /**
     * A plain [Button] with the Material chrome stripped. On a platform Material theme a `Button`
     * carries a default `stateListAnimator` that animates elevation 2dp→8dp, so even with a custom
     * rounded background it casts a grey drop shadow — which reads as a "floating card" with
     * mismatched, fuzzy corners. The iOS reporter's controls are flat and bordered, so we drop the
     * elevation and the animator to match. (Also `isAllCaps = false` once, so callers needn't.)
     */
    private fun flatButton() = Button(this).apply {
        stateListAnimator = null
        elevation = 0f
        isAllCaps = false
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius * resources.displayMetrics.density
        setColor(color)
    }

    private fun bordered(fill: Int, stroke: Int, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius * resources.displayMetrics.density
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /**
     * A tinted, fixed-size icon for use as a Button/TextView compound drawable — the Android
     * equivalent of the iOS reporter's SF Symbols. Backed by native VectorDrawable resources
     * (`res/drawable/catchdev_ic_*`, plain Material path data), so no icon library is pulled in.
     */
    private fun icon(resId: Int, sizeDp: Int, color: Int): Drawable {
        val d = (getDrawable(resId) ?: GradientDrawable()).mutate()
        d.setTint(color)
        val s = dp(sizeDp)
        d.setBounds(0, 0, s, s)
        return d
    }

    /**
     * The raw vector drawable for an [ImageView] — sized by the view's layout params and tinted
     * via `imageTintList`. Distinct from [icon], which fixes the drawable's bounds for use as a
     * Button compound drawable.
     */
    private fun iconDrawable(resId: Int): Drawable = (getDrawable(resId) ?: GradientDrawable()).mutate()

    /** A control's icon + label as a laid-out group (see [labelled]). */
    private class Labelled(val view: LinearLayout, val icon: ImageView, val label: TextView)

    /**
     * A flat control whose icon and label sit as one centred group — the icon immediately beside
     * the label ([vertical] = false) or stacked above it ([vertical] = true). This is the fix for
     * Android compound drawables, which pin the icon to the view's far edge and centre the text on
     * its own, stranding the glyph; iOS keeps the two tight together. The caller sizes/positions
     * [Labelled.view] and, for selectable controls (tabs, severity), re-tints [icon]/[label].
     */
    private fun labelled(
        iconDrawable: Drawable,
        iconSizeDp: Int,
        label: String,
        textColor: Int,
        tintIcon: Boolean,
        gapDp: Int,
        vertical: Boolean,
    ): Labelled {
        val root = LinearLayout(this).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val iconView = ImageView(this).apply {
            setImageDrawable(iconDrawable)
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (tintIcon) imageTintList = ColorStateList.valueOf(textColor)
        }
        val labelView = TextView(this).apply {
            text = label
            setTextColor(textColor)
            includeFontPadding = false
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val s = dp(iconSizeDp)
        root.addView(iconView, LinearLayout.LayoutParams(s, s).apply {
            if (vertical) bottomMargin = dp(gapDp) else marginEnd = dp(gapDp)
        })
        // Explicit WRAP width: a VERTICAL LinearLayout hands added children MATCH_PARENT width by
        // default, so the label stretched the full card and its text rendered left-aligned while
        // only the fixed-width icon centred. WRAP lets the parent's centre gravity centre it.
        root.addView(labelView, LinearLayout.LayoutParams(WRAP, WRAP))
        return Labelled(root, iconView, labelView)
    }

    /** A small filled circle — the severity chip's colour dot, matching iOS's `circle.fill`. */
    private fun dot(color: Int, sizeDp: Int): Drawable {
        val s = dp(sizeDp)
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            // Both an intrinsic size AND explicit bounds: a GradientDrawable otherwise reports an
            // intrinsic size of -1, which makes TextView's compound-drawable measurement misbehave.
            setSize(s, s)
            setBounds(0, 0, s, s)
        }
    }

    private companion object {
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        const val SCREEN_NAME = "dev.catchdev.reporter.screenName"
        const val OVERLAY_TAG = "catchdev.reporter.overlay"
        const val SENDING_HINT_TAG = "catchdev.reporter.sending.hint"
        const val SENDING_CLOSE_TAG = "catchdev.reporter.sending.close"
        const val REQ_ANNOTATE = 7001
        const val REQ_FILE = 7002
        const val MAX_FILE_BYTES = 25 * 1024 * 1024

        /** Synthetic first wheel row. Area is optional, and a wheel cannot express "nothing". */
        const val NONE_AREA = "None"

    }
}
