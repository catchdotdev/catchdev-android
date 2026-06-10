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

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = FeedbackClient()

    private var appContext: Context? = null
    private var configuration: Configuration? = null
    private var user: FeedbackUser? = null
    private var metadata: Map<String, String> = emptyMap()
    private var environment: String? = null
    private var listener: OnFeedbackSentListener? = null
    private var debugLogging = false

    private var shakeEnabled = true
    private var installed = false
    private var presenting = false
    private var reporterAlive = false

    private var sensorManager: SensorManager? = null
    private var shakeDetector: ShakeDetector? = null
    private var currentActivity: WeakReference<Activity>? = null

    @Volatile
    private var pendingScreenshot: Bitmap? = null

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

    /** Print SDK diagnostics to logcat (tag `CatchDev`). Off by default. */
    @JvmStatic
    var isDebugLoggingEnabled: Boolean
        get() = synchronized(lock) { debugLogging }
        set(value) = synchronized(lock) { debugLogging = value }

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
            ScreenshotCapturer.capture(activity) { bitmap ->
                pendingScreenshot = bitmap
                try {
                    activity.startActivity(Intent(activity, ReporterActivity::class.java))
                } catch (e: Exception) {
                    pendingScreenshot = null
                    synchronized(lock) { presenting = false }
                    Log.w(TAG, "presentReporter(): failed to launch reporter: ${e.message}")
                }
            }
        }
    }

    // ---- Internal (used by ReporterActivity) ----

    internal fun consumePendingScreenshot(): Bitmap? {
        val bitmap = pendingScreenshot
        pendingScreenshot = null
        return bitmap
    }

    internal fun submit(message: String, imageData: ByteArray?, callback: FeedbackClient.Callback) {
        val config: Configuration?
        val snapshotUser: FeedbackUser?
        val snapshotMeta: Map<String, String>
        val snapshotEnv: String?
        synchronized(lock) {
            config = configuration
            snapshotUser = user
            snapshotMeta = metadata
            snapshotEnv = environment
        }
        val context = appContext
        if (config == null || context == null) {
            val failure = Result.failure<String>(CatchDevError.NotStarted)
            notifyListener(failure)
            callback.onResult(failure)
            return
        }
        val report = FeedbackReport(message).apply {
            this.email = snapshotUser?.email
            this.userId = snapshotUser?.id
            this.environment = snapshotEnv
            this.metadata = snapshotMeta
            this.platform = DeviceContext.PLATFORM
            this.appVersion = DeviceContext.appVersion(context)
            this.appBuild = DeviceContext.appBuild(context)
            this.osVersion = DeviceContext.osVersion
            this.device = DeviceContext.device
            this.locale = DeviceContext.locale
            this.imageData = imageData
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
                    if (activity is ReporterActivity) return
                    currentActivity = WeakReference(activity)
                    registerSensor()
                }

                override fun onActivityPaused(activity: Activity) {
                    if (activity is ReporterActivity) return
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
}
