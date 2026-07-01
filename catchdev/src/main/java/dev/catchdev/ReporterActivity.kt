package dev.catchdev

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * The shake-to-report sheet, rebuilt to the "Shake to report" design: report-type tabs, a
 * description with an auto-derived title, optional severity/area, multiple attachments
 * (screenshot/record/file) with annotation, an auto-attached diagnostics disclosure, and a
 * sticky Send with sending/success overlays. Self-contained programmatic Views so it works
 * in any host app on a translucent platform theme.
 */
class ReporterActivity : Activity() {
    private val theme by lazy { ReporterColors.of(this) }
    private val uploadExecutor = Executors.newSingleThreadExecutor()

    // State
    private var reportType = ReportType.FEEDBACK
    private val drafts = mutableMapOf(ReportType.FEEDBACK to "", ReportType.BUG to "")
    private var severity: Severity? = null
    private var area: String? = null
    private val attachments = mutableListOf<PendingAttachment>()
    private val excluded = mutableSetOf<DiagnosticId>()
    private var screenName: String? = null
    private val reportId = java.util.UUID.randomUUID().toString()
    private var originalScreenshot: Bitmap? = null

    // Views
    private lateinit var rootFrame: FrameLayout
    private lateinit var description: EditText
    private lateinit var titlePreview: TextView
    private lateinit var severitySection: View
    private val severityButtons = mutableMapOf<Severity, Button>()
    private lateinit var areaButton: Button
    private lateinit var attachmentsRow: LinearLayout
    private lateinit var attachmentsScroll: HorizontalScrollView
    private lateinit var contactField: EditText
    private lateinit var diagnosticsContainer: LinearLayout
    private var diagnosticsBody: View? = null
    private lateinit var tabFeedback: Button
    private lateinit var tabBug: Button

    private var loading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        originalScreenshot = CatchDev.consumePendingScreenshot()
        screenName = CatchDev.consumePendingScreenName()

        rootFrame = FrameLayout(this).apply { setBackgroundColor(theme.bg) }
        rootFrame.addView(buildContent(), FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(rootFrame)

        originalScreenshot?.let { seedScreenshot(it) }
        refreshAttachments()
        refreshForTab()
    }

    override fun onBackPressed() {
        if (loading) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        uploadExecutor.shutdown()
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
        body.addView(buildArea())
        body.addView(buildAttachments())
        body.addView(buildContact())
        diagnosticsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(section("", diagnosticsContainer))
        buildDiagnostics()
        scroll.addView(body)
        column.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        column.addView(buildFooter())
        return column
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }
        val title = TextView(this).apply {
            text = "Send report"
            setTextColor(theme.text)
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
        }
        val close = Button(this).apply {
            text = "✕"
            setTextColor(theme.textSoft)
            setBackgroundColor(Color.TRANSPARENT)
            tag = "catchdev.reporter.cancel"
            contentDescription = "Close"
            setOnClickListener { if (!loading) finish() }
        }
        bar.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        bar.addView(close)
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
        tabFeedback = tabButton("Feedback") { switchTab(ReportType.FEEDBACK) }
        tabBug = tabButton("Bug report") { switchTab(ReportType.BUG) }
        tabs.addView(tabFeedback, LinearLayout.LayoutParams(0, dp(36), 1f))
        tabs.addView(tabBug, LinearLayout.LayoutParams(0, dp(36), 1f))
        return tabs
    }

    private fun tabButton(label: String, onClick: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setBackgroundColor(Color.TRANSPARENT)
            tag = "catchdev.reporter.tab.${if (label.startsWith("Bug")) "bug" else "feedback"}"
            setOnClickListener { onClick() }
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
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    drafts[reportType] = s?.toString() ?: ""
                    updateTitlePreview()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        box.addView(description, FrameLayout.LayoutParams(MATCH, WRAP))
        titlePreview = TextView(this).apply {
            setTextColor(theme.textMuted)
            textSize = 12f
            visibility = View.GONE
            tag = "catchdev.reporter.title"
            setPadding(0, dp(8), 0, 0)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(box)
        col.addView(titlePreview)
        return section("", col)
    }

    private fun buildSeverity(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((sev, label) in listOf(Severity.BLOCKS to "Blocks me", Severity.ANNOYING to "Annoying", Severity.MINOR to "Minor")) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                tag = "catchdev.reporter.severity.${sev.wire}"
                setOnClickListener { selectSeverity(sev) }
            }
            severityButtons[sev] = b
            row.addView(b, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
        renderSeverity()
        return section("How bad is this?", row, optional = true)
    }

    private fun buildArea(): View {
        areaButton = Button(this).apply {
            text = "Choose an area"
            isAllCaps = false
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setTextColor(theme.textFaint)
            background = bordered(theme.fieldBg, theme.border, 12f)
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
        tools.addView(toolButton("Screenshot", "catchdev.reporter.tool.screenshot") { annotatePrimaryScreenshot() })
        tools.addView(toolButton("Record", "catchdev.reporter.tool.record") { startRecording() })
        tools.addView(toolButton("Attach", "catchdev.reporter.tool.attach") { pickFile() })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(attachmentsScroll)
        col.addView(tools.also { it.setPadding(0, dp(8), 0, 0) })
        return section("Add more", col, optional = true)
    }

    private fun toolButton(label: String, tagId: String, onClick: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            setTextColor(theme.textSoft)
            background = bordered(theme.elevated, theme.border, 13f)
            tag = tagId
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
        }

    private fun buildContact(): View {
        contactField = EditText(this).apply {
            hint = "you@email.com"
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setTextColor(theme.text)
            setHintTextColor(theme.textFaint)
            textSize = 15f
            background = bordered(theme.fieldBg, theme.border, 12f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            tag = "catchdev.reporter.contact"
        }
        return section("Contact email", contactField, optional = true)
    }

    private fun buildDiagnostics() {
        diagnosticsContainer.removeAllViews()
        diagnosticsContainer.background = bordered(theme.elevated, theme.border, 14f)

        val items = buildDiagnosticItems()
        val active = { items.count { it.id !in excluded } }

        val countLabel = TextView(this).apply {
            setTextColor(theme.textMuted)
            textSize = 11f
        }
        countLabel.text = "${active()} items"

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            tag = "catchdev.reporter.diagnostics"
            isClickable = true
        }
        val headTitle = TextView(this).apply {
            text = "Included automatically"
            setTextColor(theme.text)
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
        }
        header.addView(headTitle)
        header.addView(countLabel, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(8), 0, 0, 0) })
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val chevron = TextView(this).apply { text = "▾"; setTextColor(theme.textMuted) }
        header.addView(chevron)
        diagnosticsContainer.addView(header)

        val bodyList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), 0, dp(8), dp(8))
        }
        for (item in items) bodyList.addView(diagnosticRow(item) { countLabel.text = "${active()} items" })
        diagnosticsContainer.addView(bodyList)
        diagnosticsBody = bodyList

        header.setOnClickListener {
            val open = bodyList.visibility != View.VISIBLE
            bodyList.visibility = if (open) View.VISIBLE else View.GONE
            chevron.text = if (open) "▴" else "▾"
        }
    }

    private fun diagnosticRow(item: DiagnosticItem, onChange: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(9), dp(6), dp(9))
        }
        val textColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textColumn.addView(TextView(this).apply { text = item.title; setTextColor(theme.text); textSize = 13f })
        textColumn.addView(TextView(this).apply {
            text = item.value
            setTextColor(theme.textMuted)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            maxLines = 1
        })
        row.addView(textColumn, LinearLayout.LayoutParams(0, WRAP, 1f))
        if (item.locked) {
            row.addView(TextView(this).apply { text = "required"; setTextColor(theme.textFaint); textSize = 10f; typeface = Typeface.MONOSPACE })
        } else {
            @Suppress("DEPRECATION")
            val toggle = Switch(this).apply {
                isChecked = item.id !in excluded
                tag = "catchdev.reporter.diagnostics.toggle.${item.id.wire}"
                setOnCheckedChangeListener { _, checked ->
                    if (checked) excluded.remove(item.id) else excluded.add(item.id)
                    onChange()
                }
            }
            row.addView(toggle)
        }
        return row
    }

    private fun buildFooter(): View {
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.bg)
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        val send = Button(this).apply {
            text = "Send report"
            isAllCaps = false
            textSize = 15.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(theme.actionFg)
            background = rounded(theme.actionBg, 14f)
            tag = "catchdev.reporter.send"
            setOnClickListener { send() }
        }
        footer.addView(send, LinearLayout.LayoutParams(MATCH, dp(52)))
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
        updateTitlePreview()
        severitySection.visibility = if (reportType == ReportType.BUG) View.VISIBLE else View.GONE
        styleTab(tabFeedback, reportType == ReportType.FEEDBACK)
        styleTab(tabBug, reportType == ReportType.BUG)
    }

    private fun styleTab(button: Button, selected: Boolean) {
        button.background = if (selected) rounded(theme.bg, 8f) else null
        button.setTextColor(if (selected) theme.text else theme.textMuted)
    }

    private fun updateTitlePreview() {
        val title = deriveTitle(description.text.toString())
        if (title != null) {
            titlePreview.text = "TITLE  “$title” · auto"
            titlePreview.visibility = View.VISIBLE
        } else {
            titlePreview.visibility = View.GONE
        }
    }

    private fun selectSeverity(sev: Severity) {
        severity = sev
        renderSeverity()
    }

    private fun renderSeverity() {
        for ((sev, button) in severityButtons) {
            val (tone, bg) = theme.severityTone(sev)
            val on = sev == severity
            button.background = bordered(if (on) bg else theme.elevated, if (on) tone else theme.border, 999f)
            button.setTextColor(if (on) tone else theme.textSoft)
        }
    }

    private fun showAreaMenu() {
        val menu = PopupMenu(this, areaButton)
        val options = listOf("Login", "Payments", "Performance", "Other")
        options.forEachIndexed { i, name -> menu.menu.add(0, i, i, name) }
        if (area != null) menu.menu.add(0, 99, 99, "Clear")
        menu.setOnMenuItemClickListener { item ->
            area = if (item.itemId == 99) null else options[item.itemId]
            areaButton.text = area ?: "Choose an area"
            areaButton.setTextColor(if (area == null) theme.textFaint else theme.text)
            true
        }
        menu.show()
    }

    // MARK: - Attachments

    private fun seedScreenshot(bitmap: Bitmap) {
        encodeJpeg(bitmap)?.let {
            attachments.add(PendingAttachment(AttachmentKind.SCREENSHOT, it, "image/jpeg", "screenshot.jpg", thumbnail = bitmap))
        }
    }

    private fun refreshAttachments() {
        attachmentsRow.removeAllViews()
        attachmentsScroll.visibility = if (attachments.isEmpty()) View.GONE else View.VISIBLE
        attachments.forEachIndexed { index, attachment -> attachmentsRow.addView(thumbnail(attachment, index)) }
    }

    private fun thumbnail(attachment: PendingAttachment, index: Int): View {
        val card = FrameLayout(this).apply {
            background = rounded(theme.mutedBg, 12f)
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
            AttachmentKind.RECORDING -> {
                card.setBackgroundColor(Color.parseColor("#18181b"))
                card.addView(TextView(this).apply { text = "▶"; setTextColor(Color.WHITE); gravity = Gravity.CENTER }, FrameLayout.LayoutParams(MATCH, MATCH))
            }
            AttachmentKind.FILE -> {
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
        val remove = Button(this).apply {
            text = "✕"
            textSize = 9f
            setTextColor(Color.WHITE)
            background = rounded(Color.parseColor("#b3000000"), 10f)
            tag = "catchdev.reporter.attachment.remove.$index"
            setOnClickListener { removeAttachment(attachment.id) }
        }
        card.addView(remove, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(4), dp(4), 0) })
        return card
    }

    private fun annotatePrimaryScreenshot() {
        val shot = attachments.firstOrNull { it.kind == AttachmentKind.SCREENSHOT }?.thumbnail ?: originalScreenshot ?: return
        AnnotateBridge.input = shot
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
        attachments.removeAll { it.id == id }
        refreshAttachments()
    }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_FILE)
    }

    private fun startRecording() {
        // Android screen recording requires the MediaProjection permission + a foreground
        // service; that flow is delivered separately. Surface a clear message for now.
        AlertDialog.Builder(this)
            .setTitle("Screen recording")
            .setMessage("Screen recording is coming to the Android SDK. Attach a screenshot or file for now.")
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_ANNOTATE -> if (resultCode == RESULT_OK) {
                val flattened = AnnotateBridge.output
                AnnotateBridge.output = null
                if (flattened != null) {
                    val target = attachments.firstOrNull { it.id == annotatingId } ?: attachments.firstOrNull { it.kind == AttachmentKind.SCREENSHOT }
                    target?.let {
                        encodeJpeg(flattened)?.let { bytes -> it.data = bytes }
                        it.thumbnail = flattened
                        it.annotated = true
                    }
                    refreshAttachments()
                }
                annotatingId = null
            }
            REQ_FILE -> if (resultCode == RESULT_OK) {
                val uri = data?.data ?: return
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                // Read off the main thread (avoids an ANR), size-cap BEFORE reading into
                // memory (avoids OOM), and guard against unreadable/removed files.
                uploadExecutor.execute {
                    val (name, size) = queryFileMeta(uri)
                    if (size != null && size > MAX_FILE_BYTES) {
                        runOnUiThread { if (!isFinishing) toast("That file is too large (max 25 MB).") }
                        return@execute
                    }
                    val bytes = try {
                        contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    } catch (e: Exception) {
                        null
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        when {
                            bytes == null -> toast("Couldn’t read that file.")
                            bytes.size > MAX_FILE_BYTES -> toast("That file is too large (max 25 MB).")
                            else -> {
                                attachments.add(PendingAttachment(AttachmentKind.FILE, bytes, mime, name))
                                refreshAttachments()
                            }
                        }
                    }
                }
            }
        }
    }

    // MARK: - Diagnostics list

    private fun buildDiagnosticItems(): List<DiagnosticItem> {
        val items = mutableListOf<DiagnosticItem>()
        screenName?.let { items.add(DiagnosticItem(DiagnosticId.SCREEN, "Current screen", it, false)) }
        val version = listOfNotNull(DeviceContext.appVersion(this), DeviceContext.appBuild(this)?.let { "($it)" }).joinToString(" ")
        if (version.isNotEmpty()) items.add(DiagnosticItem(DiagnosticId.VERSION, "App version", version, false))
        items.add(DiagnosticItem(DiagnosticId.DEVICE, "Device & OS", "${DeviceContext.device} · ${DeviceContext.osVersion}", false))
        CatchDev.currentUserId()?.let { items.add(DiagnosticItem(DiagnosticId.USER, "User ID", it, false)) }
        val crumbs = CatchDev.breadcrumbCount()
        if (crumbs > 0) items.add(DiagnosticItem(DiagnosticId.BREADCRUMBS, "Recent screens", "$crumbs breadcrumbs", false))
        if (CatchDev.isNetworkCaptureOn()) {
            items.add(DiagnosticItem(DiagnosticId.NETWORK, "Failed network calls", "${CatchDevNetworkCapture.snapshot().size}", false))
        }
        items.add(DiagnosticItem(DiagnosticId.SESSION, "Session ID", SessionInfo.sessionId, true))
        return items
    }

    // MARK: - Send

    private fun send() {
        val message = description.text.toString().trim()
        if (message.isEmpty()) {
            description.error = "Add a description"
            description.requestFocus()
            return
        }
        setLoading(true)
        val pending = attachments.toList()
        val contact = contactField.text.toString()
        val type = reportType
        val sev = if (type == ReportType.BUG) severity else null
        val chosenArea = area
        val excludedSnapshot = excluded.toSet()
        val name = screenName

        uploadExecutor.execute {
            try {
                val uploaded = pending.map {
                    CatchDev.uploadAttachment(it.data, it.kind, it.contentType, it.filename, it.annotated)
                }
                CatchDev.submit(
                    message = message, type = type, severity = sev, area = chosenArea,
                    contactEmail = contact, attachments = uploaded, screenName = name,
                    excluded = excludedSnapshot, reportId = reportId,
                    callback = { result ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            result.fold(
                                onSuccess = { id -> showSuccess(id.ifEmpty { reportId }) },
                                onFailure = { setLoading(false); presentError(it) },
                            )
                        }
                    },
                )
            } catch (error: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setLoading(false)
                    presentError(error)
                }
            }
        }
    }

    private fun setLoading(value: Boolean) {
        loading = value
        if (value) showSendingOverlay() else removeOverlay()
    }

    private fun showSendingOverlay() {
        removeOverlay()
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(theme.bg)
            isClickable = true
            tag = OVERLAY_TAG
        }
        overlay.addView(ProgressBar(this))
        overlay.addView(TextView(this).apply {
            text = "Sending report…"
            setTextColor(theme.text)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            tag = "catchdev.reporter.sending"
            setPadding(0, dp(16), 0, 0)
        })
        rootFrame.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun showSuccess(id: String) {
        removeOverlay()
        loading = false
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(theme.bg)
            isClickable = true
            tag = OVERLAY_TAG
            setPadding(dp(40), dp(40), dp(40), dp(40))
        }
        overlay.addView(TextView(this).apply { text = "✓"; setTextColor(theme.bugAccent); textSize = 40f; tag = "catchdev.reporter.success" })
        overlay.addView(TextView(this).apply {
            text = "Report sent"
            setTextColor(theme.text)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        })
        overlay.addView(TextView(this).apply { text = id; setTextColor(theme.textMuted); textSize = 12f; typeface = Typeface.MONOSPACE; setPadding(0, dp(12), 0, dp(20)) })
        overlay.addView(Button(this).apply {
            text = "Done"
            isAllCaps = false
            setTextColor(theme.actionFg)
            background = rounded(theme.actionBg, 12f)
            tag = "catchdev.reporter.success.done"
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(200), dp(46)))
        rootFrame.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun removeOverlay() {
        rootFrame.findViewWithTag<View>(OVERLAY_TAG)?.let { rootFrame.removeView(it) }
    }

    private fun presentError(error: Throwable) {
        if (isFinishing || isDestroyed) return
        val message = when {
            error is CatchDevError.Transport -> "Couldn’t reach the server. Check your connection and try again."
            error is CatchDevError.Server && (error.status == 401 || error.status == 403) ->
                "Feedback isn’t set up correctly for this app. Please contact the developer."
            else -> "Something went wrong. Please try again."
        }
        AlertDialog.Builder(this).setTitle("Couldn’t send report").setMessage(message).setPositiveButton("OK", null).show()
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
            col.addView(TextView(this).apply {
                text = if (optional) "$label   optional" else label
                setTextColor(theme.textMuted)
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, dp(9))
            })
        }
        col.addView(content)
        return col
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

    private companion object {
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        const val OVERLAY_TAG = "catchdev.reporter.overlay"
        const val REQ_ANNOTATE = 7001
        const val REQ_FILE = 7002
        const val MAX_FILE_BYTES = 25 * 1024 * 1024

        fun deriveTitle(text: String): String? {
            val trimmed = text.trim().replace(Regex("\\s+"), " ")
            if (trimmed.length < 6) return null
            val words = trimmed.split(" ")
            val head = words.take(7).joinToString(" ")
            val capitalized = head.replaceFirstChar { it.uppercase() }
            return capitalized + if (words.size > 7) "…" else ""
        }
    }
}
