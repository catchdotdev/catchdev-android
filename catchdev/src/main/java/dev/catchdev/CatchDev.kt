package dev.catchdev

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/**
 * Entry point for the catch.dev user-feedback SDK.
 *
 * ```kotlin
 * CatchDev.start(context, "ck_...")          // shake-to-report enabled by default
 * CatchDev.setUser("123", "a@b.com")
 * CatchDev.presentReporter()                  // or trigger manually from a button
 * ```
 *
 * Java: `CatchDev.start(context, "ck_...");`
 */
object CatchDev {

    /**
     * Java-friendly delivery callback. Invoked on the **main thread**, once per report, with its
     * final outcome — never while it is merely queued or its attachments are still uploading.
     *
     * - `(true, feedbackId, null)`: the report and every attachment were delivered.
     * - `(false, feedbackId, CatchDevAttachmentsNotDelivered)`: the report was delivered but the
     *   SDK gave up on some attachments.
     * - `(false, null, error)`: the report itself was rejected or could not be sent.
     */
    fun interface OnFeedbackSentListener {
        fun onResult(success: Boolean, feedbackId: String?, error: Throwable?)
    }

    private const val TAG = "CatchDev"
    private const val CAPTURE_WATCHDOG_MS = 8_000L

    private const val BREADCRUMB_CAPACITY = 20

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = FeedbackClient()
    private val uploader = AttachmentUploader()

    /**
     * Background drains (start, reconnect, foreground) and the legacy-directory migration. Single
     * threaded, so the migration always completes before the flush that follows it.
     */
    private val outboxExecutor = Executors.newSingleThreadExecutor()

    /**
     * The user's interactive Send, on its own thread — **never** behind [outboxExecutor].
     *
     * A drain of a full outbox is minutes of work on a weak link (each entry: a mint POST, a
     * 25 MB R2 PUT, a report POST), and the reporter is modal and un-dismissable while its send
     * is in flight. Sharing one executor meant a Send that had already landed on disk in
     * milliseconds sat behind that drain, and the "Sending report…" overlay — the only thing the
     * submit callback clears — stayed up for the whole of it.
     *
     * Two executors cannot double-deliver a report: exclusivity is enforced by the outbox itself
     * ([FeedbackOutbox.hold], which a submit takes before the entry is even visible), not by
     * their being the same thread.
     */
    private val submitExecutor = Executors.newSingleThreadExecutor()
    private var outbox: FeedbackOutbox? = null
    private var delivery: OutboxDelivery? = null
    private var connectivityWatched = false

    private var appContext: Context? = null
    private var configuration: Configuration? = null
    private var user: FeedbackUser? = null
    private var metadata: Map<String, String> = emptyMap()
    private var environment: String? = null
    private var listener: OnFeedbackSentListener? = null
    private var debugLogging = false

    private var breadcrumbsEnabled = true
    private var networkCaptureEnabled = false
    private val breadcrumbs = ArrayDeque<Breadcrumb>()

    private var shakeEnabled = true
    private var contactFieldEnabled = false

    /** The built-in area list used when the host doesn't set its own. */
    @JvmField
    val DEFAULT_AREAS: List<String> = listOf("Login", "Payments", "Performance", "Other")

    // Declared after DEFAULT_AREAS on purpose: an `object`'s property initializers run in
    // declaration order, so referencing it earlier would leave this null at class-init time.
    private var areaList: List<String> = DEFAULT_AREAS
    private var screenshotAttachmentEnabled = true
    private var installed = false
    private var presenting = false
    private var reporterAlive = false

    /** Started (visible) Activities. 0 → 1 is "the app entered the foreground" — see [install]. */
    private var startedActivities = 0

    private var sensorManager: SensorManager? = null
    private var shakeDetector: ShakeDetector? = null
    private var currentActivity: WeakReference<Activity>? = null

    @Volatile
    private var pendingScreenshot: Bitmap? = null

    @Volatile
    private var pendingScreenName: String? = null

    // ---- Public API ----

    /** Start the SDK. `endpoint` defaults to the production catch.dev API. */
    @JvmStatic
    @JvmOverloads
    fun start(context: Context, apiKey: String, endpoint: String? = null) {
        val application = context.applicationContext as? Application
        val appCtx = context.applicationContext
        synchronized(lock) {
            appContext = appCtx
            configuration = Configuration(apiKey, endpoint ?: Configuration.DEFAULT_ENDPOINT)
            if (outbox == null) {
                val box = FeedbackOutbox(FeedbackOutbox.defaultDirectory(appCtx), onEvicted = ::onOutboxEviction)
                outbox = box
                delivery = OutboxDelivery(box, client, uploader)
            }
        }
        if (application != null) {
            install(application)
        } else {
            Log.w(TAG, "start(): could not obtain an Application from the context; shake-to-report and presentReporter() are disabled.")
        }
        watchConnectivity(appCtx)
        // Adopt an outbox an older SDK left in filesDir (which Auto Backup copies off-device)
        // before draining. On the outbox executor: it is disk IO, and being single-threaded it
        // also guarantees the move completes before the flush that follows reads the directory.
        outboxExecutor.execute { runCatching { FeedbackOutbox.migrateLegacyDirectory(appCtx) } }
        // Drain anything a previous run left queued (offline, or killed mid-send).
        flushOutbox()
    }

    @JvmStatic
    fun setUser(id: String?, email: String?) = synchronized(lock) { user = FeedbackUser(id, email) }

    /**
     * Set (or clear) just the end user's email — a first-class way to pre-fill the report's
     * contact address without prompting. Used as the report email whenever the in-reporter
     * Contact field is hidden or left blank. Preserves any previously set user id.
     */
    @JvmStatic
    fun setUserEmail(email: String?) = synchronized(lock) { user = FeedbackUser(user?.id, email) }

    /** Replace all custom metadata. Use [putMetadata] to add/update a single key. */
    @JvmStatic
    fun setMetadata(metadata: Map<String, String>) = synchronized(lock) { this.metadata = metadata }

    /** Add or update a single custom metadata key (merges into the existing map). */
    @JvmStatic
    fun putMetadata(key: String, value: String) =
        synchronized(lock) { metadata = metadata + (key to value) }

    @JvmStatic
    fun setEnvironment(environment: String?) = synchronized(lock) { this.environment = environment }

    @JvmStatic
    fun setOnFeedbackSentListener(listener: OnFeedbackSentListener?) =
        synchronized(lock) { this.listener = listener }

    /** Whether shaking the device opens the reporter. Defaults to `true`. */
    @JvmStatic
    var isShakeToReportEnabled: Boolean
        get() = synchronized(lock) { shakeEnabled }
        set(value) {
            synchronized(lock) { shakeEnabled = value }
            shakeDetector?.isEnabled = value
        }

    /**
     * Whether the reporter shows the **Contact email** field. Defaults to `false` — most apps
     * identify the user via [setUser] / [setUserEmail] instead of asking again. When shown, a
     * non-empty entry overrides the configured user email.
     */
    @JvmStatic
    var isContactFieldEnabled: Boolean
        get() = synchronized(lock) { contactFieldEnabled }
        set(value) = synchronized(lock) { contactFieldEnabled = value }

    /**
     * The areas offered by the reporter's **Area** picker, in the order shown.
     *
     * Defaults to [DEFAULT_AREAS]. Set your own to match how your app is actually divided
     * (`["Checkout", "Search", "Profile", …]`); the picker scrolls, so a long list is fine.
     * Set an **empty list** to hide the Area field entirely.
     *
     * Area stays optional either way — the picker offers a "None" row.
     */
    @JvmStatic
    var areas: List<String>
        get() = synchronized(lock) { areaList }
        // Blank entries would render as an unpickable empty row.
        set(value) = synchronized(lock) { areaList = value.filter { it.isNotBlank() } }

    /**
     * Whether a screenshot of the screen that spawned the reporter is automatically attached
     * (and available to annotate via the Screenshot tool). Defaults to `true`. Disable for
     * apps that never want an auto-capture — the reporter then opens with no screenshot, and
     * the user attaches evidence via the File tool instead.
     */
    @JvmStatic
    var isScreenshotAttachmentEnabled: Boolean
        get() = synchronized(lock) { screenshotAttachmentEnabled }
        set(value) = synchronized(lock) { screenshotAttachmentEnabled = value }

    /**
     * Whether the SDK records the screens the user visits (by activity), sent with each report
     * as its breadcrumbs. Defaults to `true`. Turn it off if screen titles can contain personal
     * data: no new screens are recorded, though each report still names the screen it was sent
     * from. The same switch as iOS's `isAutomaticBreadcrumbsEnabled`.
     */
    @JvmStatic
    var isAutomaticBreadcrumbsEnabled: Boolean
        get() = synchronized(lock) { breadcrumbsEnabled }
        set(value) = synchronized(lock) { breadcrumbsEnabled = value }

    /** Print SDK diagnostics to logcat (tag `CatchDev`). Off by default. */
    @JvmStatic
    var isDebugLoggingEnabled: Boolean
        get() = synchronized(lock) { debugLogging }
        set(value) = synchronized(lock) { debugLogging = value }

    /**
     * Whether the SDK captures the host app's FAILED network calls for the reporter's
     * "Failed network calls" diagnostic. Off by default. The SDK doesn't intercept the host's
     * networking, so when enabled the host feeds failures via [recordFailedRequest], typically
     * from a one-line OkHttp `Interceptor`. Example:
     * https://catch.dev/docs/android#failed-network-calls
     */
    @JvmStatic
    var isNetworkCaptureEnabled: Boolean
        get() = synchronized(lock) { networkCaptureEnabled }
        set(value) = synchronized(lock) { networkCaptureEnabled = value }

    /** Record a failed host request for the diagnostic (no-op unless capture is enabled). */
    @JvmStatic
    fun recordFailedRequest(method: String, url: String, status: Int) {
        if (synchronized(lock) { networkCaptureEnabled }) {
            CatchDevNetworkCapture.record(method, url, status)
        }
    }

    /** Open the reporter manually (e.g. from a "Send feedback" button). */
    @JvmStatic
    fun presentReporter() {
        if (synchronized(lock) { configuration } == null) {
            Log.w(TAG, "presentReporter() called before start(context, apiKey) — ignored.")
            return
        }
        val alreadyPresenting = synchronized(lock) {
            if (presenting) true else { presenting = true; false }
        }
        if (alreadyPresenting) return

        // Watchdog: if the reporter never launches (e.g. a PixelCopy callback is dropped),
        // release the latch so the next shake/trigger still works.
        mainHandler.postDelayed({
            synchronized(lock) { if (presenting && !reporterAlive) presenting = false }
        }, CAPTURE_WATCHDOG_MS)

        // Capture + present on the main thread, so presentReporter() is safe from any thread.
        mainHandler.post {
            val activity = currentActivity?.get()
            if (activity == null) {
                synchronized(lock) { presenting = false }
                Log.w(TAG, "presentReporter(): no foreground activity available — ignored.")
                return@post
            }
            pendingScreenName = ScreenName.of(activity)
            val launch = {
                try {
                    activity.startActivity(Intent(activity, ReporterActivity::class.java))
                } catch (e: Exception) {
                    pendingScreenshot = null
                    synchronized(lock) { presenting = false }
                    Log.w(TAG, "presentReporter(): failed to launch reporter: ${e.message}")
                }
            }
            if (synchronized(lock) { screenshotAttachmentEnabled }) {
                ScreenshotCapturer.capture(activity) { bitmap ->
                    pendingScreenshot = bitmap
                    launch()
                }
            } else {
                pendingScreenshot = null
                launch()
            }
        }
    }

    // ---- Internal (used by ReporterActivity) ----

    internal fun consumePendingScreenshot(): Bitmap? {
        val bitmap = pendingScreenshot
        pendingScreenshot = null
        return bitmap
    }

    internal fun consumePendingScreenName(): String? {
        val name = pendingScreenName
        pendingScreenName = null
        return name
    }

    /** Test-only: seed a screenshot so the reporter shows an attachment without a live capture. */
    internal fun setPendingScreenshotForTesting(bitmap: Bitmap) {
        pendingScreenshot = bitmap
    }

    /** Configured end-user id, for the reporter's "User ID" diagnostic row. */
    internal fun currentUserId(): String? = synchronized(lock) { user?.id }

    /** Number of breadcrumbs currently in the trail, for the diagnostics summary. */
    internal fun breadcrumbCount(): Int = synchronized(lock) { breadcrumbs.size }

    /** The trail is process-wide, so tests start from an empty one. */
    internal fun clearBreadcrumbsForTesting() = synchronized(lock) { breadcrumbs.clear() }

    internal fun isNetworkCaptureOn(): Boolean = synchronized(lock) { networkCaptureEnabled }

    /**
     * Persist a report + its not-yet-uploaded attachment bytes to the durable outbox, then
     * deliver: upload each blob, POST the report, delete the entry on the backend's ack.
     *
     * PERSIST FIRST — the disk write happens before any network call, so an offline send is
     * *queued*, never lost, and the reporter can honestly report success. [callback] receives
     * [OutboxDelivery.Outcome.Queued] in that case (NOT an error), or
     * [OutboxDelivery.Outcome.AttachmentsPending] when the report landed but an attachment
     * didn't; the host's [OnFeedbackSentListener] fires only on a final outcome.
     *
     * Blocking on the calling thread until the entry is on disk — call off the main thread.
     */
    internal fun submit(
        message: String,
        type: ReportType = ReportType.FEEDBACK,
        severity: Severity? = null,
        area: String? = null,
        contactEmail: String? = null,
        attachments: List<PendingBlob> = emptyList(),
        screenName: String? = null,
        excluded: Set<DiagnosticId> = emptySet(),
        reportId: String? = null,
        callback: (OutboxDelivery.Outcome) -> Unit,
    ) {
        val config: Configuration?
        val snapshotUser: FeedbackUser?
        val snapshotMeta: Map<String, String>
        val snapshotEnv: String?
        val snapshotBreadcrumbs: List<Breadcrumb>
        val captureOn: Boolean
        synchronized(lock) {
            config = configuration
            snapshotUser = user
            snapshotMeta = metadata
            snapshotEnv = environment
            snapshotBreadcrumbs = breadcrumbs.toList()
            captureOn = networkCaptureEnabled
        }
        val context = appContext
        if (config == null || context == null) {
            val failure = OutboxDelivery.Outcome.Rejected(CatchDevError.NotStarted)
            notifyListener(failure)
            callback(failure)
            return
        }
        val report =
            FeedbackReport(message).apply {
                reportId?.let { this.reportId = it }
                this.type = type
                this.severity = severity
                this.area = area
                val contact = contactEmail?.trim()
                this.email = if (!contact.isNullOrEmpty()) contact else snapshotUser?.email
                this.userId = snapshotUser?.id
                this.environment = snapshotEnv
                this.metadata = snapshotMeta
                // Starts empty: each attachment's reference is folded in as its bytes land in R2.
                this.attachments = emptyList()
                this.screenName = screenName
                this.platform = DeviceContext.PLATFORM
                this.appVersion = DeviceContext.appVersion(context)
                this.appBuild = DeviceContext.appBuild(context)
                this.osVersion = DeviceContext.osVersion
                this.device = DeviceContext.device
                this.locale = DeviceContext.locale
                this.timezone = DeviceContext.timezone
                // Diagnostics: session is always attached; the rest honor user exclusions.
                this.sessionId = SessionInfo.sessionId
                this.breadcrumbs = snapshotBreadcrumbs
                if (captureOn) this.failedRequests = CatchDevNetworkCapture.snapshot()
                if (DiagnosticId.SCREEN in excluded) this.screenName = null
                if (DiagnosticId.USER in excluded) this.userId = null
                if (DiagnosticId.BREADCRUMBS in excluded) this.breadcrumbs = emptyList()
                if (DiagnosticId.NETWORK in excluded) this.failedRequests = emptyList()
                if (DiagnosticId.VERSION in excluded) {
                    this.appVersion = null
                    this.appBuild = null
                }
                if (DiagnosticId.DEVICE in excluded) {
                    this.device = null
                    this.osVersion = null
                }
            }
        val box = synchronized(lock) { outbox }
        val deliverer = synchronized(lock) { delivery }
        // PERSIST FIRST: report + every attachment's raw bytes hit the disk before we touch
        // the network, so being offline queues the report instead of failing it.
        //
        // Take ownership BEFORE the entry exists on disk. `enqueue` publishes report.json on the
        // caller's thread, while a reconnect can fire flushOutbox() at any moment; without the
        // hold, that flush would load its own copy of this very entry and deliver it in parallel
        // with us — POSTing the report twice, firing OnFeedbackSentListener twice, and (because
        // each copy folds uploaded attachment refs into its OWN report) shipping one of them with
        // an empty attachments list before deleting the entry that held the refs.
        var persisted = false
        if (box != null && deliverer != null) {
            box.hold(report.reportId)
            persisted = box.enqueue(report, attachments)
            if (!persisted) box.release(report.reportId)
        }
        // The user's Send runs on its own executor, so it can never queue behind a background
        // drain of the outbox — the reporter is modal until this callback fires.
        submitExecutor.execute {
            val outcome =
                try {
                    if (persisted && box != null && deliverer != null) {
                        try {
                            // Delivered by id: the worker re-reads the entry from disk, so it can
                            // never act on a stale in-memory report.
                            deliverer.deliverHeld(report.reportId, config)
                        } finally {
                            box.release(report.reportId)
                        }
                    } else {
                        // Persistence unavailable (unwritable filesDir, disk full): best-effort
                        // in-memory send — nothing is durable, so a failure is an error.
                        sendWithoutOutbox(report, attachments, config)
                    }
                } catch (error: Throwable) {
                    // NOTHING may escape this Runnable. An uncaught throwable on an executor
                    // thread reaches the default UncaughtExceptionHandler and kills the HOST app —
                    // and the two lines below would never run, so the reporter would sit on its
                    // un-dismissable "Sending report…" overlay forever and the host's listener
                    // would never hear about this report at all. A durably persisted entry is
                    // still on disk, so "queued" is the honest outcome; without one there is
                    // nothing to retry and the honest outcome is the error.
                    log("delivery failed unexpectedly: ${error.message}")
                    if (persisted) OutboxDelivery.Outcome.Queued else OutboxDelivery.Outcome.Rejected(error)
                }
            notifyListener(outcome)
            callback(outcome)
        }
    }

    /**
     * Deliver every queued report. Safe to call often — it no-ops on an empty outbox, and
     * overlapping flushes coalesce ([OutboxDelivery.flush]).
     */
    internal fun flushOutbox() {
        val config = synchronized(lock) { configuration } ?: return
        val deliverer = synchronized(lock) { delivery } ?: return
        outboxExecutor.execute {
            // Same reason as the submit path: an uncaught throwable here would kill the host
            // process. The entries stay on disk and the next flush retries them.
            try {
                deliverer.flush(config) { outcome -> notifyListener(outcome) }
            } catch (error: Throwable) {
                log("outbox flush failed: ${error.message}")
            }
        }
    }

    /**
     * Test hook: wipe the outbox so a test launch never inherits a previous run's queue, and
     * re-root it at the CURRENT context's directory — a JVM-level test harness hands the SDK a
     * fresh app context (and a fresh temp `noBackupFilesDir`) per test, while this `object`'s
     * state survives, so the outbox would otherwise still point at the previous test's directory.
     */
    internal fun clearOutboxForTesting() {
        val context = synchronized(lock) { outbox?.clear(); appContext } ?: return
        synchronized(lock) {
            val box = FeedbackOutbox(FeedbackOutbox.defaultDirectory(context), onEvicted = ::onOutboxEviction)
            outbox = box
            delivery = OutboxDelivery(box, client, uploader)
        }
    }

    /**
     * Fallback when nothing could be persisted: upload + POST straight from memory, by the same
     * rules as the outbox (at most [AttachmentCap.MAX] attachments, try every one, always POST
     * the report). With nothing on disk to retry from, an incomplete attempt is final at once;
     * the reporter keeps the same report id, so tapping Send again re-sends and the backend
     * dedupes.
     */
    private fun sendWithoutOutbox(
        report: FeedbackReport,
        blobs: List<PendingBlob>,
        config: Configuration,
    ): OutboxDelivery.Outcome {
        val (kept, dropped) = AttachmentCap.split(blobs) { it.kind == AttachmentKind.SCREENSHOT }
        for (blob in dropped) {
            warn("report ${report.reportId} has more than ${AttachmentCap.MAX} attachments: dropped a ${blob.kind.wire} attachment")
        }
        val failures = mutableListOf<Pair<PendingBlob, Throwable>>()
        for (blob in kept) {
            try {
                report.attachments = report.attachments +
                    uploader.upload(blob.data, blob.kind, blob.contentType, blob.filename, blob.annotated, config)
            } catch (error: Throwable) {
                failures += blob to error
            }
        }
        val sent =
            try {
                client.sendBlocking(report, config)
            } catch (error: Throwable) {
                log("send failed and the report could not be persisted: ${error.message}")
                return OutboxDelivery.Outcome.Rejected(error)
            }
        // Same normalization as the outbox path: never hand the host an empty feedback id.
        val id = sent.id.ifEmpty { report.reportId }
        val listed = report.attachments.size
        val unstored = sent.attachmentsStored?.let { (listed - it).coerceAtLeast(0) } ?: 0
        if (failures.isEmpty() && unstored == 0) return OutboxDelivery.Outcome.Delivered(id)
        for ((blob, error) in failures) {
            warn("attachment of kind ${blob.kind.wire} of report ${report.reportId} was not delivered (no outbox to retry from): ${error.message}")
        }
        repeat(unstored) {
            warn("an attachment of report ${report.reportId} was not stored by the server ($listed listed, ${sent.attachmentsStored} stored)")
        }
        return OutboxDelivery.Outcome.Rejected(
            CatchDevAttachmentsNotDelivered(report.reportId, failures.size + unstored, failures.firstOrNull()?.second),
            id,
        )
    }

    /**
     * Flush the outbox whenever the device gets a network again. Needs `ACCESS_NETWORK_STATE`
     * (declared in the library manifest); if a host strips it, monitoring is simply skipped and
     * queued reports still go out on the next [start].
     */
    private fun watchConnectivity(context: Context) {
        synchronized(lock) {
            if (connectivityWatched) return
            connectivityWatched = true
        }
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (manager == null) {
            synchronized(lock) { connectivityWatched = false }
            return
        }
        try {
            manager.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        flushOutbox()
                    }
                },
            )
        } catch (e: Exception) {
            // Missing permission / too many callbacks: fall back to flushing on start() only.
            synchronized(lock) { connectivityWatched = false }
            Log.w(TAG, "connectivity monitoring unavailable; queued reports flush on next start(): ${e.message}")
        }
    }

    /** The outbox evicted a report to stay under its caps: that's its final outcome. */
    private fun onOutboxEviction(evicted: FeedbackOutbox.EvictedReport) {
        log("outbox evicted report ${evicted.reportId}")
        notifyListener(outcomeForEviction(evicted))
    }

    /**
     * What the host hears about an evicted report. If a POST was ever acked, the text is in the
     * dashboard and only attachments were lost; otherwise the whole report is gone.
     */
    internal fun outcomeForEviction(evicted: FeedbackOutbox.EvictedReport): OutboxDelivery.Outcome.Rejected {
        val full = CatchDevOutboxFull(evicted.reportId)
        if (evicted.attempts < 1) return OutboxDelivery.Outcome.Rejected(full)
        // An acked entry is only still queued because something is missing; when its bytes
        // all uploaded, what's missing is a reference the backend didn't store — at least one.
        val missing = evicted.missingAttachments.coerceAtLeast(1)
        return OutboxDelivery.Outcome.Rejected(
            CatchDevAttachmentsNotDelivered(evicted.reportId, missing, full),
            evicted.feedbackId ?: evicted.reportId,
        )
    }

    /**
     * Deliver the outcome to the host listener on the main thread — final outcomes only. A
     * durably *queued* report is NOT a delivery, and neither is a report whose attachments are
     * still uploading: the listener fires once the whole report has landed, or for good failed.
     */
    private fun notifyListener(outcome: OutboxDelivery.Outcome) {
        val current = synchronized(lock) { listener } ?: return
        when (outcome) {
            is OutboxDelivery.Outcome.Delivered ->
                mainHandler.post { current.onResult(true, outcome.feedbackId, null) }
            is OutboxDelivery.Outcome.Rejected ->
                mainHandler.post { current.onResult(false, outcome.feedbackId, outcome.error) }
            OutboxDelivery.Outcome.Queued, is OutboxDelivery.Outcome.AttachmentsPending -> Unit
        }
    }

    internal fun log(message: String) {
        if (synchronized(lock) { debugLogging }) Log.d(TAG, message)
    }

    /** Always logged, debug logging or not: for the SDK giving up on the user's data. */
    internal fun warn(message: String) {
        Log.w(TAG, message)
    }

    // ---- Lifecycle / shake wiring ----

    private fun install(application: Application) {
        synchronized(lock) {
            if (installed) return
            installed = true
        }
        sensorManager = application.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        shakeDetector = ShakeDetector(::onShake).also { it.isEnabled = isShakeToReportEnabled }

        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    if (activity is ReporterActivity) synchronized(lock) { reporterAlive = true }
                }

                override fun onActivityResumed(activity: Activity) {
                    if (activity is ReporterActivity || activity is AnnotateActivity) return
                    currentActivity = WeakReference(activity)
                    recordBreadcrumb(ScreenName.of(activity))
                    registerSensor()
                }

                override fun onActivityPaused(activity: Activity) {
                    if (activity is ReporterActivity || activity is AnnotateActivity) return
                    unregisterSensor()
                }

                override fun onActivityDestroyed(activity: Activity) {
                    // Don't release the latch on a config-change recreation (a reporter is
                    // still on screen); only when it's genuinely finishing.
                    if (activity is ReporterActivity && !activity.isChangingConfigurations) {
                        synchronized(lock) {
                            reporterAlive = false
                            presenting = false
                        }
                    }
                }

                /**
                 * The app came back to the foreground (first Activity started, i.e. the count
                 * went 0 → 1). Flush: a report queued by a 5xx or a 429 while the device stays
                 * on the same network would otherwise never be retried for the life of the
                 * process — `onAvailable` only fires when connectivity *changes*, and `start()`
                 * runs once. The iOS twin flushes on `didBecomeActive` for the same reason.
                 *
                 * A config-change recreation also dips the count to 0 and flushes once more;
                 * that is a no-op on an empty outbox and cannot double-send (the entry's hold
                 * serializes deliveries), so it isn't worth special-casing.
                 */
                override fun onActivityStarted(activity: Activity) {
                    val enteredForeground = synchronized(lock) { startedActivities++ == 0 }
                    if (enteredForeground) flushOutbox()
                }

                override fun onActivityStopped(activity: Activity) {
                    synchronized(lock) { if (startedActivities > 0) startedActivities-- }
                }

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            },
        )
    }

    private fun registerSensor() {
        val manager = sensorManager ?: return
        val detector = shakeDetector ?: return
        val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        manager.registerListener(detector, accelerometer, SensorManager.SENSOR_DELAY_UI)
    }

    private fun unregisterSensor() {
        val manager = sensorManager ?: return
        val detector = shakeDetector ?: return
        manager.unregisterListener(detector)
    }

    private fun onShake() {
        if (isShakeToReportEnabled) presentReporter()
    }

    /** Append a visited screen to the bounded breadcrumb trail (no-op when disabled). */
    internal fun recordBreadcrumb(screen: String) {
        synchronized(lock) {
            if (!breadcrumbsEnabled) return
            breadcrumbs.addLast(Breadcrumb(screen, Timestamps.now()))
            while (breadcrumbs.size > BREADCRUMB_CAPACITY) breadcrumbs.removeFirst()
        }
    }
}
