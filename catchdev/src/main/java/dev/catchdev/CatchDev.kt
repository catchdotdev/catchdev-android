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
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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

    private val lock = Any()

    /**
     * Made when it is first used, not as this object loads, and so is the hint's. An app's unit
     * tests run on the plain JVM, where every method of Android's throws, and [traceparent] must
     * work there: the README adds it in an OkHttp interceptor, which those tests run.
     * `TraceparentWithoutAndroidTest` holds this.
     */
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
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

    /** [reset] came before the first [start], when there was no context to find the queue with. */
    private var purgeOnStart = false

    /**
     * How many times [reset] has run in this process, and a name for the process. A reporter
     * takes both with the trace it opens in ([ReporterTrace]): a reset since then, or a new
     * process, takes that trace away from its report ([stillHolds]). A new process draws a new
     * name; in one process, only a test does.
     */
    private var resets = 0
    private var process = UUID.randomUUID().toString()

    private var appContext: Context? = null
    private var configuration: Configuration? = null

    /** The endpoint the SDK sends to, or null when it isn't started. For tests. */
    internal val endpointForTesting: String? get() = synchronized(lock) { configuration?.endpoint }
    private var user: FeedbackUser? = null
    private var metadata: Map<String, String> = emptyMap()
    private var environment: String? = null
    private var listener: OnFeedbackSentListener? = null
    private var debugLogging = false

    private var networkCaptureEnabled = false

    /** Has a lock of its own, which may be taken under [lock] and never the other way round. */
    private val screens = Screens()

    private var shakeEnabled = true
    private var shakeHintEnabled = true
    private var shakeHintInterval = 7
    private var contactFieldEnabled = false

    /** The built-in area list used when the host doesn't set its own. */
    @JvmField
    val DEFAULT_AREAS: List<String> = listOf("Login", "Payments", "Performance", "Other")

    // Declared after DEFAULT_AREAS on purpose: an `object`'s property initializers run in
    // declaration order, so referencing it earlier would leave this null at class-init time.
    private var areaList: List<String> = DEFAULT_AREAS
    private var screenshotAttachmentEnabled = true
    private var appearance = ReporterAppearance.AUTOMATIC
    private var installed = false
    private var presenting = false
    private var reporterAlive = false

    /** How many times [presentReporter] has taken the latch. A watchdog acts only for its own. */
    private var presents = 0

    /** The watchdog of the call that holds the latch, until its reporter is created. */
    private var captureWatchdog: Runnable? = null

    /** Started (visible) Activities. 0 → 1 is "the app entered the foreground" — see [install]. */
    private var startedActivities = 0

    private var sensorManager: SensorManager? = null

    /** Whether the device has the sensor a shake is felt with. Without one there is nothing to hint at. */
    @Volatile
    private var canFeelAShake = false

    /** The last of the app's activities stopped to be made again (a rotation): the app has not left the screen. */
    private var remakingActivities = false
    private var shakeDetector: ShakeDetector? = null
    private var currentActivity: WeakReference<Activity>? = null

    /**
     * The "Shake to Report" hint. Has a lock of its own, which is never held while it asks for
     * [hintConditions], so [lock] and it are never taken one inside the other.
     */
    internal val shakeHint = ShakeHint(::hintConditions)

    @Volatile
    private var pendingScreenshot: Bitmap? = null

    /**
     * The capture for the reporter about to open ran and produced nothing (a secure screen, a
     * window not laid out, a capture that failed), so the reporter says the report has no
     * screenshot. False when screenshots are turned off: then none was expected.
     */
    @Volatile
    private var pendingScreenshotFailed = false

    @Volatile
    private var pendingScreenName: String? = null

    /** The trace that was current as the reporter about to open was asked for: taken with its screen's name. */
    @Volatile
    private var pendingTrace: ReporterTrace? = null

    // ---- Public API ----

    /**
     * Start the SDK. `endpoint` defaults to the production catch.dev API.
     *
     * The endpoint must be an `https://` URL. Plain `http://` is accepted only for a backend on
     * your own machine: `localhost`, `127.0.0.1`, `[::1]`, and `10.0.2.2`, the emulator's name
     * for the machine it runs on. Any other endpoint is refused: an error is logged (tag
     * `CatchDev`), the SDK stays stopped, and nothing is sent. Null or blank means the default,
     * as on iOS: a blank value is usually a host's config entry that was never filled in.
     *
     * Calling it again with another key or endpoint switches to that one. Reports still queued
     * from before are never sent there: they wait for a start with their own key and endpoint,
     * for up to 30 days. To delete them at once — when a user signs out — call [reset].
     */
    @JvmStatic
    @JvmOverloads
    fun start(context: Context, apiKey: String, endpoint: String? = null) {
        val application = context.applicationContext as? Application
        val appCtx = context.applicationContext
        val target = endpoint?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: Configuration.DEFAULT_ENDPOINT
        val allowed = Http.isAllowed(target)
        val purge: Boolean
        synchronized(lock) {
            appContext = appCtx
            // A refused endpoint stops the SDK. Carrying on with the previous configuration would
            // send to the very place the host just asked to leave.
            configuration = if (allowed) Configuration(apiKey, target) else null
            if (outbox == null) {
                val box = FeedbackOutbox(FeedbackOutbox.defaultDirectory(appCtx), onEvicted = ::onOutboxEviction)
                outbox = box
                delivery = OutboxDelivery(box, client, uploader)
            }
            purge = purgeOnStart
            purgeOnStart = false
        }
        // On the outbox executor, ahead of the flush below: disk IO, and nothing may be sent first.
        if (purge) outboxExecutor.execute { purgeFiles(appCtx) }
        if (!allowed) {
            Log.e(
                TAG,
                "start(): the endpoint must be an https:// URL. Plain http:// is accepted only for " +
                    "localhost, 127.0.0.1, [::1] and 10.0.2.2. CatchDev is not started and no report will be sent.",
            )
            return
        }
        if (application != null) {
            install(application)
        } else {
            Log.w(TAG, "start(): could not obtain an Application from the context; shake-to-report and presentReporter() are disabled.")
        }
        watchConnectivity(appCtx)
        shakeHint.started(appCtx)
        // The hint's config, when the app is on screen now. When it is not (a start in
        // Application.onCreate, or in a process started for a receiver), the request waits for
        // the app to come to the foreground: no hint can show before that.
        if (synchronized(lock) { startedActivities } > 0) shakeHint.refresh()
        // Adopt an outbox an older SDK left in filesDir (which Auto Backup copies off-device)
        // before draining. On the outbox executor: it is disk IO, and being single-threaded it
        // also guarantees the move completes before the flush that follows reads the directory.
        outboxExecutor.execute {
            runCatching { FeedbackOutbox.migrateLegacyDirectory(appCtx) }
            // Files a reporter staged and never sent, because the process died with it open. Only
            // once they are a day old: start() runs in every process of the app, and this one may
            // not know of a reporter open in another.
            AttachmentStaging.reap(appCtx)
        }
        // Drain anything a previous run left queued (offline, or killed mid-send).
        flushOutbox()
    }

    /**
     * Who is using the app, sent with each report. Pass the id alone, your own id for the person,
     * to keep email addresses out of Catch: `setUser("u_123")`. A report then has no address to
     * answer unless the person types one in the Contact email field.
     */
    @JvmStatic
    @JvmOverloads
    fun setUser(id: String?, email: String? = null) = synchronized(lock) { user = FeedbackUser(id, email) }

    /**
     * Set (or clear) just the end user's email — a first-class way to pre-fill the report's
     * contact address without prompting. Used as the report email whenever the in-reporter
     * Contact field is hidden or left blank. Preserves any previously set user id.
     */
    @JvmStatic
    fun setUserEmail(email: String?) = synchronized(lock) { user = FeedbackUser(user?.id, email) }

    /**
     * Forget the current end user. Call it when they sign out, so that nothing of theirs is left
     * for the next person who uses the app on this device.
     *
     * - Deletes every report still queued on the device, attachments included. They are not
     *   sent, and [OnFeedbackSentListener] is not called for them. A report whose upload is
     *   already under way may still arrive. Files left staged by a reporter that is no longer
     *   open go too.
     * - Clears the identity set with [setUser] / [setUserEmail], the custom metadata, the
     *   breadcrumb trail and the recorded failed requests.
     * - Starts a new session id and a new trace ([traceparent]), so reports and requests from
     *   before and after can't be linked by them. A reporter that is open sends its report with
     *   no trace.
     *
     * The SDK stays started: the key, the endpoint, the environment and the options are kept.
     * The files are deleted before this returns. Called before [start], it clears what is in
     * memory and the queue is deleted by the next [start].
     */
    @JvmStatic
    fun reset() {
        val context: Context?
        synchronized(lock) {
            user = null
            metadata = emptyMap()
            screens.clearTrail()
            // The trace an open reporter was opened in no longer goes with its report.
            resets++
            // Under the lock submit() snapshots the user with, so a report has the old user and
            // the old session, or the new session and no user.
            SessionInfo.rotate()
            context = appContext
            if (context == null) purgeOnStart = true
        }
        CatchDevNetworkCapture.clear()
        if (context != null) purgeFiles(context)
    }

    /**
     * Delete what [reset] promises: the queue, and what reporters left staged. [start]'s own
     * cleanup waits a day before it takes a staging folder (see [AttachmentStaging.reap]); a
     * sign-out must not leave the last user's files behind that long.
     */
    private fun purgeFiles(context: Context) {
        FeedbackOutbox.purge(context)
        AttachmentStaging.reap(context, minAgeMs = 0)
    }

    /** Replace all custom metadata. Use [putMetadata] to add/update a single key. */
    @JvmStatic
    fun setMetadata(metadata: Map<String, String>) = synchronized(lock) { this.metadata = metadata }

    /** Add or update a single custom metadata key (merges into the existing map). */
    @JvmStatic
    fun putMetadata(key: String, value: String) =
        synchronized(lock) { metadata = metadata + (key to value) }

    @JvmStatic
    fun setEnvironment(environment: String?) = synchronized(lock) { this.environment = environment }

    /**
     * Hear each report's final outcome, once. Set it before [start] to also hear of the reports an
     * earlier run left queued: [start] begins sending those at once, and an outcome that arrives
     * while no listener is set is not kept for a later one.
     */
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
            hintSwitched(value)
        }

    /**
     * Whether the SDK shows the "Shake to Report" hint: a small pill, a phone beside the words
     * "Shake" and "Report", that slides into the bottom corner of the screen about a second after
     * a screen of the app resumes, when it is due, and is gone 4.7 seconds later. Defaults to `true`.
     *
     * It is a notice only: it takes no touches and no focus, so a tap where it is reaches the
     * app's view under it. It waits while the screen's window lacks the focus (a dialog is over
     * it). Its words are the string resources `catchdev_shake_hint_shake` and
     * `catchdev_shake_hint_report`, and a screen reader says `catchdev_shake_hint`; the app can
     * override all three.
     *
     * The hint tells people the app can be shaken, so it shows only while
     * [isShakeToReportEnabled] is on. A switch for it is in the app's Settings in the
     * catch.dev dashboard: the SDK fetches them once a day, and shows no hint
     * before it has them. How often it shows is [shakeHintIntervalDays].
     *
     * Set it to `false` and nothing is shown, and nothing is fetched.
     */
    @JvmStatic
    var isShakeHintEnabled: Boolean
        get() = synchronized(lock) { shakeHintEnabled }
        set(value) {
            synchronized(lock) { shakeHintEnabled = value }
            hintSwitched(value)
        }

    /**
     * The hint is shown at most once in this many days. Defaults to `7`. `0` is every launch of
     * the app: once per process, and not again when the app comes back to the front in the same
     * process. A negative value is `0`.
     */
    @JvmStatic
    var shakeHintIntervalDays: Int
        get() = synchronized(lock) { shakeHintInterval }
        set(value) = synchronized(lock) { shakeHintInterval = value.coerceAtLeast(0) }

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
     * Whether the reporter is light or dark. By default ([ReporterAppearance.AUTOMATIC]) it is as
     * the screen it opens over: the phone's setting, or the app's own when the app sets its night
     * mode with `AppCompatDelegate.setDefaultNightMode`. An app that draws its own dark theme
     * without telling Android (a Compose theme with its own switch) sets
     * [ReporterAppearance.DARK] or [ReporterAppearance.LIGHT] when that switch changes. Read as the
     * reporter is asked for.
     */
    @JvmStatic
    var reporterAppearance: ReporterAppearance
        get() = synchronized(lock) { appearance }
        set(value) = synchronized(lock) { appearance = value }

    /**
     * Name the screen that is showing now. A report sent from it carries the name, and so does the
     * trail of screens visited, which goes with each report as its breadcrumbs.
     *
     * Without a name a screen goes by its activity: the activity's title, or else its class name.
     * An app that shows all its screens in one activity (Jetpack Compose, or fragments) has to say
     * which one it is showing, or every report names the same activity.
     *
     * Call it each time the screen changes, from the code that decides what shows. A call in each
     * screen as it appears isn't always enough: when a screen closes, the one below it may not make
     * its call again, and reports keep the closed one's name. What to write for Compose, for
     * fragments and for Navigation: https://catch.dev/docs/android#screen-names-and-breadcrumbs
     *
     * - The name belongs to the activity in front, and stays until you give it another: while the
     *   user goes elsewhere and comes back, when the device is rotated, and after [reset].
     * - A new name adds the screen to the trail, the same name again doesn't. With
     *   [isAutomaticBreadcrumbsEnabled] off, the trail holds only the screens you name.
     * - `null` or a blank name goes back to the activity's own.
     * - In an activity's `onCreate`, call it after `super.onCreate()`.
     * - It is cut to 200 characters. Don't put personal data in it: name the screen, not whose it is.
     *
     * Call it from any thread and at any time. While there is no activity, or before [start], the
     * name waits for the next activity.
     */
    @JvmStatic
    fun setScreen(name: String?) = screens.setName(name)

    /**
     * Whether the SDK records the screens the user visits by itself (by activity), sent with each
     * report as its breadcrumbs. Defaults to `true`. Turn it off if screen titles can contain
     * personal data: the trail then holds only the screens you name with [setScreen], though each
     * report still names the screen it was sent from, and only those screens start a trace
     * ([traceparent]). The same switch as iOS's `isAutomaticBreadcrumbsEnabled`.
     */
    @JvmStatic
    var isAutomaticBreadcrumbsEnabled: Boolean
        get() = screens.recordsUnnamed
        set(value) {
            screens.recordsUnnamed = value
        }

    /**
     * A `traceparent` header for a request your app makes to its own servers:
     * `00-<trace id>-<span id>-01`, in the format of W3C Trace Context, which OpenTelemetry uses.
     * A server that reads it reports the errors of that request in the same trace, and Catch's
     * dashboard links them to the reports sent from the same screen.
     *
     * - The trace is the screen's. Each visit that the trail of breadcrumbs records starts one: a
     *   new screen, or a new name given with [setScreen]. It is recorded when the activity is
     *   resumed, so a screen's requests in `onCreate` and `onStart` carry the trace of the screen
     *   before it, except the first screen after [start] or [reset]: its trace starts as its
     *   activity is made, or at the first [start] when that comes later in its `onCreate`, and its
     *   visit keeps it. Coming back from the background, a rotation and the reporter start none.
     *   With [isAutomaticBreadcrumbsEnabled] off, only the screens you name start one. A report
     *   carries the trace of the screen it was written on, and [reset] starts a new one: a
     *   reporter open across it sends no trace.
     * - Each call has a new span id: call it once for each request.
     * - With [sampled] `false` the value ends in `00` instead of `01`. A server that follows its
     *   caller's choice, as OpenTelemetry's default sampler does, then records nothing of that
     *   request.
     *
     * Call it from any thread, before [start] too. It sends and stores nothing.
     */
    @JvmStatic
    @JvmOverloads
    fun traceparent(sampled: Boolean = true): String = TraceIds.traceparent(screens.traceId, sampled)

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

    /**
     * Record a failed host request for the diagnostic (no-op unless capture is enabled).
     *
     * Only the method, `scheme://host/path` and the status are kept. The query string, the
     * fragment, credentials in the URL and path parameters (`;jsessionid=…`) are dropped before
     * anything is stored. The path itself is kept, so don't pass a URL whose path is a secret.
     * What is kept of the URL is cut to 300 characters, and the method to 16.
     */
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
            Log.w(TAG, "presentReporter(): CatchDev is not started (no start(context, apiKey), or its endpoint was refused) — ignored.")
            return
        }
        // Watchdog: if the reporter never launches (e.g. a PixelCopy callback is dropped),
        // release the latch so the next shake/trigger still works. It speaks for this call
        // alone: one left over from a reporter that opened and closed must not free the latch a
        // later call holds while its reporter is on the way, or a second would open over it.
        val watchdog: Runnable
        val present: Int
        synchronized(lock) {
            if (presenting) return
            presenting = true
            present = ++presents
            watchdog = Runnable {
                synchronized(lock) {
                    if (presents != present) return@synchronized
                    captureWatchdog = null
                    if (presenting && !reporterAlive) presenting = false
                }
            }
            captureWatchdog = watchdog
        }
        mainHandler.postDelayed(watchdog, CAPTURE_WATCHDOG_MS)

        // Capture + present on the main thread, so presentReporter() is safe from any thread.
        mainHandler.post {
            val activity = currentActivity?.get()
            if (activity == null) {
                synchronized(lock) { presenting = false }
                Log.w(TAG, "presentReporter(): no foreground activity available — ignored.")
                return@post
            }
            // The hint is in the window the screenshot is of: it goes first, and the capture
            // waits until the window has been drawn without it. That takes two frames, in which
            // the screen may have gone: the picture is of the one in front then.
            shakeHint.whenGone {
                val inFront = currentActivity?.get()
                val from = if (inFront != null && !inFront.isDestroyed) inFront else null
                if (from == null) {
                    synchronized(lock) { presenting = false }
                    Log.w(TAG, "presentReporter(): the screen in front went away — ignored.")
                } else {
                    pendingScreenName = screens.nameOf(from)
                    // With the name and the screenshot: a report sent later, from the queue,
                    // still names the trace of the screen it was written on.
                    pendingTrace = traceForReporter()
                    captureAndLaunch(from, present)
                }
            }
        }
    }

    /** Main thread: take the screenshot of [activity]'s screen, if screenshots are on, and open the reporter over it. */
    private fun captureAndLaunch(activity: Activity, present: Int) {
        val launch = {
            try {
                val dark = ReporterColors.darkFor(activity, synchronized(lock) { appearance })
                activity.startActivity(
                    Intent(activity, ReporterActivity::class.java)
                        .putExtra(ReporterColors.EXTRA_DARK, dark)
                        .putExtra(ReporterRequest.EXTRA_PRESENT, present),
                )
            } catch (e: Exception) {
                pendingScreenshot = null
                pendingScreenshotFailed = false
                synchronized(lock) { presenting = false }
                Log.w(TAG, "presentReporter(): failed to launch reporter: ${e.message}")
            }
        }
        if (synchronized(lock) { screenshotAttachmentEnabled }) {
            ScreenshotCapturer.capture(activity) { bitmap ->
                pendingScreenshot = bitmap
                pendingScreenshotFailed = bitmap == null
                launch()
            }
        } else {
            pendingScreenshot = null
            pendingScreenshotFailed = false
            launch()
        }
    }

    // ---- Internal (used by ReporterActivity) ----

    internal fun consumePendingScreenshot(): Bitmap? {
        val bitmap = pendingScreenshot
        pendingScreenshot = null
        return bitmap
    }

    /** Whether the reporter opening now was meant to have a screenshot and the capture made none. */
    internal fun consumeScreenshotFailed(): Boolean {
        val failed = pendingScreenshotFailed
        pendingScreenshotFailed = false
        return failed
    }

    internal fun consumePendingScreenName(): String? {
        val name = pendingScreenName
        pendingScreenName = null
        return name
    }

    internal fun consumePendingTrace(): ReporterTrace? {
        val trace = pendingTrace
        pendingTrace = null
        return trace
    }

    /**
     * The trace of the screen that shows now, for a reporter that opens on it. Taken under the
     * lock [reset] holds, so a reset comes before both the trace and the count, or after both.
     */
    internal fun traceForReporter(): ReporterTrace =
        synchronized(lock) { ReporterTrace(screens.traceId, process, resets) }

    /**
     * Whether [trace] still goes with a report: it was taken in this process, and there was no
     * [reset] since. One taken in a process that has ended never goes: a reset in that process,
     * after the reporter saved its state, can't be known here, so its report goes without a trace.
     */
    internal fun stillHolds(trace: ReporterTrace): Boolean = synchronized(lock) {
        trace.process == process && trace.resets == resets
    }

    /** Test-only: seed a screenshot so the reporter shows an attachment without a live capture. */
    internal fun setPendingScreenshotForTesting(bitmap: Bitmap) {
        pendingScreenshot = bitmap
        pendingScreenshotFailed = false
    }

    /** Configured end-user id, for the reporter's "User ID" diagnostic row. */
    internal fun currentUserId(): String? = synchronized(lock) { user?.id }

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
     *
     * Returns whether it is on disk. From then on nobody needs to wait for [callback]: the outbox
     * delivers the report by itself, in this process or the next.
     */
    internal fun submit(
        message: String,
        type: ReportType = ReportType.FEEDBACK,
        severity: Severity? = null,
        area: String? = null,
        contactEmail: String? = null,
        attachments: List<PendingBlob> = emptyList(),
        screenName: String? = null,
        trace: ReporterTrace? = null,
        excluded: Set<DiagnosticId> = emptySet(),
        reportId: String? = null,
        callback: (OutboxDelivery.Outcome) -> Unit,
    ): Boolean {
        val config: Configuration?
        val snapshotUser: FeedbackUser?
        val snapshotMeta: Map<String, String>
        val snapshotEnv: String?
        val snapshotBreadcrumbs: List<Breadcrumb>
        val snapshotSession: String
        val snapshotTraceId: String?
        val captureOn: Boolean
        synchronized(lock) {
            config = configuration
            snapshotUser = user
            snapshotMeta = metadata
            snapshotEnv = environment
            snapshotBreadcrumbs = screens.trail()
            snapshotSession = SessionInfo.sessionId // with the user: reset() rotates it under this lock
            // The same: a reporter opened before a reset sends no trace from before it.
            snapshotTraceId = trace?.takeIf(::stillHolds)?.traceId
            captureOn = networkCaptureEnabled
        }
        val context = appContext
        if (config == null || context == null) {
            val failure = OutboxDelivery.Outcome.Rejected(CatchDevError.NotStarted)
            notifyListener(failure)
            callback(failure)
            return false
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
                // The reporter's, from when it was opened: never the trace current now.
                this.traceId = snapshotTraceId
                this.platform = DeviceContext.PLATFORM
                this.appVersion = DeviceContext.appVersion(context)
                this.appBuild = DeviceContext.appBuild(context)
                this.osVersion = DeviceContext.osVersion
                this.device = DeviceContext.device
                this.locale = DeviceContext.locale
                this.timezone = DeviceContext.timezone
                // Diagnostics: session is always attached; the rest honor user exclusions.
                this.sessionId = snapshotSession
                this.breadcrumbs = snapshotBreadcrumbs
                if (captureOn) this.failedRequests = CatchDevNetworkCapture.snapshot()
                if (DiagnosticId.SCREEN in excluded) {
                    this.screenName = null
                    // It leads to the server's errors from that visit: it says as much about
                    // where the user was as the screen's name. The breadcrumbs keep theirs.
                    this.traceId = null
                }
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
            // Stamped with the key and endpoint in force NOW: a later start() with another pair
            // must not be able to send it.
            persisted = box.enqueue(report, attachments, config.destination)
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
                        sendWithoutOutbox(report, attachments, config, deliverer)
                    }
                } catch (error: Throwable) {
                    // NOTHING may escape this Runnable. An uncaught throwable on an executor
                    // thread reaches the default UncaughtExceptionHandler and kills the HOST app —
                    // and the two lines below would never run, so the reporter would sit on its
                    // un-dismissable "Sending report…" overlay forever and the host's listener
                    // would never hear about this report at all. A durably persisted entry is
                    // still on disk, so "queued" is the honest outcome; without one there is
                    // nothing to retry and the honest outcome is the error.
                    log("delivery failed unexpectedly: ${failureKind(error)}")
                    if (persisted) OutboxDelivery.Outcome.Queued else OutboxDelivery.Outcome.Rejected(error)
                }
            notifyListener(outcome)
            callback(outcome)
        }
        return persisted
    }

    /**
     * Deliver every report queued under the current key and endpoint. Safe to call often — it
     * no-ops on an empty outbox, and overlapping flushes coalesce ([OutboxDelivery.flush]).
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
                log("outbox flush failed: ${failureKind(error)}")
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

    /** Test hook: block until every flush (and purge) queued so far has run. */
    internal fun awaitOutboxIdleForTesting() {
        outboxExecutor.submit {}.get(30, TimeUnit.SECONDS)
    }

    /**
     * Test hook: back to how things are before the first [start]. This `object` otherwise stays
     * started, and rooted at one test's directory, for the life of the test JVM.
     */
    internal fun stopForTesting() = synchronized(lock) {
        appContext = null
        configuration = null
        outbox = null
        delivery = null
        purgeOnStart = false
        startedActivities = 0
        remakingActivities = false
        // As in a new process: a reporter's saved state comes from the one that ended.
        process = UUID.randomUUID().toString()
        resets = 0
        screens.forgetForTesting()
        shakeHint.forgetForTesting()
    }

    /**
     * Fallback when nothing could be persisted: upload + POST straight from memory, by the same
     * rules as the outbox (at most [AttachmentCap.MAX] attachments, try every one, always POST
     * the report). With nothing on disk to retry from, an incomplete attempt is final at once;
     * the reporter keeps the same report id, so tapping Send again re-sends and the backend
     * dedupes.
     *
     * The backend's 429 wait holds here too ([OutboxDelivery.isDeferred]), as on iOS: inside it
     * nothing is sent, and with nothing saved to send later the report ends refused, as the 429
     * it would have met. A 429 met here records its wait for every other delivery.
     */
    private fun sendWithoutOutbox(
        report: FeedbackReport,
        blobs: List<PendingBlob>,
        config: Configuration,
        deliverer: OutboxDelivery?,
    ): OutboxDelivery.Outcome {
        val (kept, dropped) = AttachmentCap.split(blobs) { it.kind == AttachmentKind.SCREENSHOT }
        for (blob in dropped) {
            warn("report ${report.reportId} has more than ${AttachmentCap.MAX} attachments: dropped a ${blob.kind.wire} attachment")
        }
        val destination = config.destination
        val refusedForNow = OutboxDelivery.Outcome.Rejected(CatchDevError.Server(429))
        val failures = mutableListOf<Pair<PendingBlob, Throwable>>()
        for (blob in kept) {
            // Left out, as enqueue does: never mint an upload for a file that isn't there.
            if (!blob.isAvailable()) {
                warn(PendingBlob.unreadableWarning(report.reportId, blob))
                continue
            }
            if (deliverer?.isDeferred(destination) == true) return refusedForNow
            try {
                report.attachments = report.attachments + blob.upload(uploader, config)
            } catch (error: Throwable) {
                if (deliverer?.deferIfAsked(error, destination) == true) return OutboxDelivery.Outcome.Rejected(error)
                failures += blob to error
            }
        }
        if (deliverer?.isDeferred(destination) == true) return refusedForNow
        val sent =
            try {
                client.sendBlocking(report, config)
            } catch (error: Throwable) {
                deliverer?.deferIfAsked(error, destination)
                log("send failed and the report could not be persisted: ${failureKind(error)}")
                return OutboxDelivery.Outcome.Rejected(error)
            }
        // Same normalization as the outbox path: never hand the host an empty feedback id.
        val id = sent.id.ifEmpty { report.reportId }
        val listed = report.attachments.size
        val unstored = sent.attachmentsStored?.let { (listed - it).coerceAtLeast(0) } ?: 0
        if (failures.isEmpty() && unstored == 0) return OutboxDelivery.Outcome.Delivered(id)
        for ((blob, error) in failures) {
            warn("attachment of kind ${blob.kind.wire} of report ${report.reportId} was not delivered (no outbox to retry from): ${failureKind(error)}")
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

    /** The outbox dropped a report, to stay under its caps or for its age: that's its final outcome. */
    private fun onOutboxEviction(evicted: FeedbackOutbox.EvictedReport) {
        log("outbox dropped report ${evicted.reportId}")
        notifyListener(outcomeForEviction(evicted))
    }

    /**
     * What the host hears about a report the outbox evicted or let expire. If a POST was ever
     * acked, the text is in the dashboard and only attachments were lost; otherwise the whole
     * report is gone.
     */
    internal fun outcomeForEviction(evicted: FeedbackOutbox.EvictedReport): OutboxDelivery.Outcome.Rejected {
        val cause: Exception =
            if (evicted.expired) CatchDevReportExpired(evicted.reportId) else CatchDevOutboxFull(evicted.reportId)
        if (evicted.attempts < 1) return OutboxDelivery.Outcome.Rejected(cause)
        // An acked entry is only still queued because something is missing; when its bytes
        // all uploaded, what's missing is a reference the backend didn't store — at least one.
        val missing = evicted.missingAttachments.coerceAtLeast(1)
        return OutboxDelivery.Outcome.Rejected(
            CatchDevAttachmentsNotDelivered(evicted.reportId, missing, cause),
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
        screens.started()
        sensorManager = application.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        canFeelAShake =
            try {
                sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
            } catch (error: Throwable) {
                false
            }
        shakeDetector = ShakeDetector(::onShake).also { it.isEnabled = isShakeToReportEnabled }

        application.registerActivityLifecycleCallbacks(screens)
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    if (activity is ReporterActivity) {
                        // A reporter is here, and holds the latch until it is destroyed: also one
                        // nobody asked for now (Android made it again after ending the process).
                        // The watchdog of the call it came of has nothing left to watch. A
                        // reporter that came of an earlier call, late, leaves this one's alone.
                        val cameOf = activity.intent?.getIntExtra(ReporterRequest.EXTRA_PRESENT, 0) ?: 0
                        val watchdog = synchronized(lock) {
                            reporterAlive = true
                            presenting = true
                            if (cameOf == presents) captureWatchdog.also { captureWatchdog = null } else null
                        }
                        watchdog?.let(mainHandler::removeCallbacks)
                    }
                }

                override fun onActivityResumed(activity: Activity) {
                    if (activity is ReporterActivity || activity is AnnotateActivity) return
                    currentActivity = WeakReference(activity)
                    registerSensor()
                    shakeHint.resumed(activity)
                }

                override fun onActivityPaused(activity: Activity) {
                    if (activity is ReporterActivity || activity is AnnotateActivity) return
                    unregisterSensor()
                    shakeHint.left(activity)
                }

                override fun onActivityDestroyed(activity: Activity) {
                    shakeHint.left(activity)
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
                 *
                 * The hint's config is another matter: that is a request, and a rotation is not
                 * the app coming back. It is asked for only when the count rose from 0 for any
                 * other reason.
                 */
                override fun onActivityStarted(activity: Activity) {
                    val (enteredForeground, remade) = synchronized(lock) {
                        val entered = startedActivities++ == 0
                        val remade = remakingActivities
                        remakingActivities = false
                        entered to remade
                    }
                    if (enteredForeground) {
                        flushOutbox()
                        if (!remade) shakeHint.refresh()
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    synchronized(lock) {
                        if (startedActivities > 0) startedActivities--
                        remakingActivities = startedActivities == 0 && activity.isChangingConfigurations
                    }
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

    /** What the hint may do now, or null when it may not show: not started, or switched off. */
    private fun hintConditions(): ShakeHint.Conditions? = synchronized(lock) {
        val current = configuration
        if (current == null || !shakeEnabled || !shakeHintEnabled || !canFeelAShake) {
            null
        } else {
            ShakeHint.Conditions(
                current,
                shakeHintInterval,
                appearance,
                reporterOpen = presenting || reporterAlive,
                // In a rotation no activity is started for a moment, and the app is on screen all the same.
                onScreen = startedActivities > 0 || remakingActivities,
            )
        }
    }

    /** The hint, or shake to report, was switched: off takes a hint that shows away, on asks for its config. */
    private fun hintSwitched(on: Boolean) {
        if (!on) {
            mainHandler.post { shakeHint.remove() }
        } else if (synchronized(lock) { startedActivities } > 0) {
            shakeHint.refresh()
        }
    }
}

/** What a request for the reporter puts on the reporter's intent. */
internal object ReporterRequest {
    /** Which call to `presentReporter` the reporter came of. */
    const val EXTRA_PRESENT = "dev.catchdev.reporter.present"
}
