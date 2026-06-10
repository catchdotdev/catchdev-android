package dev.catch.catchdev

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Bundle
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

    /** Java-friendly delivery callback (called on a background thread). */
    fun interface OnFeedbackSentListener {
        fun onResult(success: Boolean, feedbackId: String?, error: Throwable?)
    }

    private val lock = Any()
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

    private var sensorManager: SensorManager? = null
    private var shakeDetector: ShakeDetector? = null
    private var currentActivity: WeakReference<Activity>? = null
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
        if (application != null) install(application)
    }

    @JvmStatic
    fun setUser(id: String?, email: String?) = synchronized(lock) { user = FeedbackUser(id, email) }

    @JvmStatic
    fun setMetadata(metadata: Map<String, String>) = synchronized(lock) { this.metadata = metadata }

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
            log("presentReporter() called before start(context, apiKey)")
            return
        }
        val activity = currentActivity?.get()
        if (activity == null) {
            log("presentReporter(): no foreground activity available")
            return
        }
        val alreadyPresenting = synchronized(lock) {
            if (presenting) true else { presenting = true; false }
        }
        if (alreadyPresenting) return

        ScreenshotCapturer.capture(activity) { bitmap ->
            pendingScreenshot = bitmap
            try {
                activity.startActivity(Intent(activity, ReporterActivity::class.java))
            } catch (e: Exception) {
                pendingScreenshot = null
                synchronized(lock) { presenting = false }
                log("presentReporter(): failed to launch reporter: ${e.message}")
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

    private fun notifyListener(result: Result<String>) {
        val current = synchronized(lock) { listener } ?: return
        result.fold(
            onSuccess = { current.onResult(true, it, null) },
            onFailure = { current.onResult(false, null, it) },
        )
    }

    internal fun log(message: String) {
        if (synchronized(lock) { debugLogging }) Log.d("CatchDev", message)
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
                    if (activity is ReporterActivity) synchronized(lock) { presenting = false }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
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
