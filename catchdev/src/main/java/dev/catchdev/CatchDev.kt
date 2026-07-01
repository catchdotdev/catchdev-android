package dev.catchdev

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.lang.ref.WeakReference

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

    /** Java-friendly delivery callback. Invoked on the **main thread**. */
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
    private var screenshotAttachmentEnabled = true
    private var installed = false
    private var presenting = false
    private var reporterAlive = false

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
        synchronized(lock) {
            appContext = context.applicationContext
            configuration = Configuration(apiKey, endpoint ?: Configuration.DEFAULT_ENDPOINT)
        }
        if (application != null) {
            install(application)
        } else {
            Log.w(TAG, "start(): could not obtain an Application from the context; shake-to-report and presentReporter() are disabled.")
        }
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
     * Whether a screenshot of the screen that spawned the reporter is automatically attached
     * (and available to annotate via the Screenshot tool). Defaults to `true`. Disable for
     * apps that never want an auto-capture — the reporter then opens with no screenshot, and
     * the user attaches evidence via the File tool instead.
     */
    @JvmStatic
    var isScreenshotAttachmentEnabled: Boolean
        get() = synchronized(lock) { screenshotAttachmentEnabled }
        set(value) = synchronized(lock) { screenshotAttachmentEnabled = value }

    /** Print SDK diagnostics to logcat (tag `CatchDev`). Off by default. */
    @JvmStatic
    var isDebugLoggingEnabled: Boolean
        get() = synchronized(lock) { debugLogging }
        set(value) = synchronized(lock) { debugLogging = value }

    /**
     * Whether the SDK captures the host app's FAILED network calls for the reporter's
     * "Failed network calls" diagnostic. Off by default. Android has no process-wide HTTP
     * hook, so when enabled the host feeds failures via [recordFailedRequest] — typically
     * from a one-line OkHttp `Interceptor` or an `HttpURLConnection` wrapper (see README).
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

    internal fun isNetworkCaptureOn(): Boolean = synchronized(lock) { networkCaptureEnabled }

    /** Upload one attachment to R2 via a presigned URL. Blocking — call off the main thread. */
    internal fun uploadAttachment(
        data: ByteArray,
        kind: AttachmentKind,
        contentType: String,
        filename: String?,
        annotated: Boolean,
    ): Attachment {
        val config = synchronized(lock) { configuration } ?: throw CatchDevError.NotStarted
        return uploader.upload(data, kind, contentType, filename, annotated, config)
    }

    internal fun submit(
        message: String,
        type: ReportType = ReportType.FEEDBACK,
        severity: Severity? = null,
        area: String? = null,
        contactEmail: String? = null,
        attachments: List<Attachment> = emptyList(),
        screenName: String? = null,
        excluded: Set<DiagnosticId> = emptySet(),
        reportId: String? = null,
        imageData: ByteArray? = null,
        callback: FeedbackClient.Callback,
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
            val failure = Result.failure<String>(CatchDevError.NotStarted)
            notifyListener(failure)
            callback.onResult(failure)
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
                this.attachments = attachments
                this.screenName = screenName
                this.platform = DeviceContext.PLATFORM
                this.appVersion = DeviceContext.appVersion(context)
                this.appBuild = DeviceContext.appBuild(context)
                this.osVersion = DeviceContext.osVersion
                this.device = DeviceContext.device
                this.locale = DeviceContext.locale
                this.timezone = DeviceContext.timezone
                this.imageData = imageData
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
        client.send(report, config) { result ->
            notifyListener(result)
            callback.onResult(result)
        }
    }

    /** Deliver the result to the host listener on the main thread. */
    private fun notifyListener(result: Result<String>) {
        val current = synchronized(lock) { listener } ?: return
        mainHandler.post {
            result.fold(
                onSuccess = { current.onResult(true, it, null) },
                onFailure = { current.onResult(false, null, it) },
            )
        }
    }

    internal fun log(message: String) {
        if (synchronized(lock) { debugLogging }) Log.d(TAG, message)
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

                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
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
    private fun recordBreadcrumb(screen: String) {
        synchronized(lock) {
            if (!breadcrumbsEnabled) return
            breadcrumbs.addLast(Breadcrumb(screen, Timestamps.now()))
            while (breadcrumbs.size > BREADCRUMB_CAPACITY) breadcrumbs.removeFirst()
        }
    }
}
