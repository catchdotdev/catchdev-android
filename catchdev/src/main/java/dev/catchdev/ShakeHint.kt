package dev.catchdev

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Decides when the "Shake to Report" hint shows, and keeps its config fresh.
 *
 * **Shown** about a second after an activity of the app's comes to the front (or after the first
 * config arrives while one is there), for about four seconds, when all of this holds
 * ([Conditions], and the file [ShakeHintStore] keeps):
 * the SDK is started; shake to report and the hint are both on; a config has been fetched for
 * this key and endpoint, and says `enabled`; the hint is due ([isDue]); the reporter is not open.
 *
 * **The config** is fetched off the main thread, one request at a time, when there is none for
 * this key and endpoint or the one there is older than a day ([isStale]). It is asked for when
 * the app comes to the foreground, and at `start` when the app is there already; never in the
 * background, where no hint could show. A request that fails is not repeated: the next time the
 * app comes to the foreground asks again, and what was fetched before stays in use meanwhile.
 *
 * **Never in a screenshot.** The hint is in the app's own window, which is what the reporter
 * takes a picture of. [whenGone] takes it out and waits until the window has been drawn without
 * it: a view that was removed is still in the picture until then.
 *
 * Threads: what touches a view or [front] runs on the main thread, and says so. Disk and network
 * run on [background]. The rest is guarded by [lock].
 */
internal class ShakeHint(
    /** What the SDK is set to now, or null when no hint may show: not started, or switched off. */
    private val conditions: () -> Conditions?,
    /** The hint was tapped. */
    private val onTap: () -> Unit,
) {
    class Conditions(
        val configuration: Configuration,
        val intervalDays: Int,
        val appearance: ReporterAppearance,
        /** The reporter is open, or on its way. */
        val reporterOpen: Boolean,
    )

    /** Wall-clock time: what "a day old" and "seven days ago" are measured by. A test's way in. */
    @Volatile
    var clock: () -> Long = System::currentTimeMillis

    /** How long the hint stays once it has slid in. A test that has to tap it gives it longer. */
    @Volatile
    var visibleMs = VISIBLE_MS

    private val http = Http()
    private val main = Handler(Looper.getMainLooper())

    /** Threads that end when idle, so the SDK keeps none for a request made once a day. */
    private val background = Executors.newCachedThreadPool { work ->
        Thread(work, "catchdev-shake-hint").apply { isDaemon = true }
    }

    private val lock = Any()
    private var store: ShakeHintStore? = null
    private var refreshing = false

    /** With an interval of 0 the hint shows once per process, however often the app comes back. */
    private var shownThisProcess = false

    // Main thread only.
    private var front: WeakReference<Activity>? = null
    private var view: ShakeHintView? = null
    private var pendingLook: Runnable? = null
    private val hide = Runnable { view?.slideOut { remove() } }
    private var settling = false
    private val waitingForItGone = ArrayList<() -> Unit>()

    /** `start` was called: [context] is where the hint's file is. */
    fun started(context: Context) = synchronized(lock) { store = ShakeHintStore(ShakeHintStore.file(context)) }

    /**
     * Fetch the config if there is none for the current key and endpoint, or it is a day old.
     * From any thread. Does nothing while a fetch is under way.
     */
    fun refresh() {
        val asked = conditions() ?: return
        val store = synchronized(lock) {
            if (refreshing) return
            (store ?: return).also { refreshing = true }
        }
        val destination = asked.configuration.destination
        inBackground {
            try {
                if (isStale(store.read(), destination, clock())) {
                    val config = ShakeHintConfig.fetch(http, asked.configuration)
                    store.saveConfig(destination, config, clock())
                    CatchDev.log("shake hint: fetched its config (enabled: ${config.enabled})")
                }
            } catch (error: Throwable) {
                CatchDev.log("shake hint: its config could not be fetched (${failureKind(error)}); the next return to the app asks again")
            } finally {
                synchronized(lock) { refreshing = false }
            }
            // `start` switched to another key or endpoint meanwhile: that one has had no turn.
            val now = conditions()
            if (now != null && now.configuration.destination != destination) refresh() else main.post(::lookSoon)
        }
    }

    /** Main thread: [activity], one of the app's, came to the front. */
    fun resumed(activity: Activity) {
        front = WeakReference(activity)
        lookSoon()
    }

    /** Main thread: [activity] left the front, or is gone. The hint goes with it, at once. */
    fun left(activity: Activity) {
        // With two of the app's screens side by side, the hint may be in the one that is not [front].
        if (view?.context === activity) remove()
        if (front?.get() !== activity) return
        front = null
        pendingLook?.let(main::removeCallbacks)
        pendingLook = null
        remove()
    }

    /** Main thread: take the hint out now, with no animation. Used when it is switched off, too. */
    fun remove() {
        main.removeCallbacks(hide)
        val shown = view ?: return
        view = null
        shown.detach()
        // Two frames: the first one's callbacks run before the window is drawn without the hint,
        // the second one's after that drawing was handed over. A copy of the window asked for
        // from then on comes after it.
        settling = true
        val frames = Choreographer.getInstance()
        frames.postFrameCallback {
            frames.postFrameCallback {
                settling = false
                val waiting = waitingForItGone.toList()
                waitingForItGone.clear()
                waiting.forEach { it() }
            }
        }
    }

    /**
     * Main thread: run [action] once the hint is out of the window and out of what is drawn of it.
     * At once when no hint was showing.
     */
    fun whenGone(action: () -> Unit) {
        remove()
        if (settling) waitingForItGone += action else action()
    }

    /** Main thread: look in [SHOW_DELAY_MS] whether to show the hint, unless that is arranged or it shows. */
    private fun lookSoon() {
        if (pendingLook != null || view != null || front?.get() == null) return
        val look = Runnable {
            pendingLook = null
            look()
        }
        pendingLook = look
        main.postDelayed(look, SHOW_DELAY_MS)
    }

    private fun look() {
        val activity = front?.get() ?: return
        val now = conditions() ?: return
        if (now.reporterOpen) return
        val store = synchronized(lock) { store } ?: return
        inBackground {
            val saved = store.read()
            val config = saved.configFor(now.configuration.destination)
            val shownBefore = synchronized(lock) { shownThisProcess }
            if (config?.enabled == true && isDue(saved.lastShownAt, clock(), now.intervalDays, shownBefore)) {
                main.post { show(activity, config) }
            }
        }
    }

    /** Main thread. Things may have changed since [look] read the file: look again at what is in memory. */
    private fun show(activity: Activity, config: ShakeHintConfig) {
        val now = conditions() ?: return
        if (now.reporterOpen || view != null || front?.get() !== activity) return
        val hint = ShakeHintView(activity, config, ReporterColors.darkFor(activity, now.appearance))
        hint.setOnClickListener {
            // Out of the window before the reporter takes its picture of it.
            remove()
            onTap()
        }
        if (!hint.attach(activity)) return
        view = hint
        synchronized(lock) { shownThisProcess = true }
        val at = clock()
        val store = synchronized(lock) { store }
        inBackground { store?.saveShown(at) }
        main.postDelayed(hide, ShakeHintView.SLIDE_MS + visibleMs)
        CatchDev.log("shake hint: shown")
    }

    /** On a background thread. Nothing it throws may reach the host app. */
    private fun inBackground(work: () -> Unit) {
        busy.incrementAndGet()
        try {
            background.execute {
                try {
                    work()
                } catch (error: Throwable) {
                    CatchDev.log("shake hint: ${error.javaClass.simpleName}")
                } finally {
                    busy.decrementAndGet()
                }
            }
        } catch (error: Throwable) {
            busy.decrementAndGet()
            CatchDev.log("shake hint: ${error.javaClass.simpleName}")
        }
    }

    /** Background work asked for and not finished. Only [awaitIdleForTesting] reads it. */
    private val busy = AtomicInteger()

    /** Test hook: block until the background work asked for so far is done. Not from the main thread's own posts. */
    fun awaitIdleForTesting() {
        val deadline = System.nanoTime() + 30_000_000_000
        while (busy.get() > 0 && System.nanoTime() < deadline) Thread.sleep(5)
        check(busy.get() == 0) { "the shake hint's background work did not finish" }
    }

    /** Test hook: as in a new process, before `start`. The file stays. */
    fun forgetForTesting() {
        synchronized(lock) {
            store = null
            shownThisProcess = false
        }
    }

    /** Test hook: the activity the hint takes to be in front, or null. Main thread. */
    fun frontForTesting(): Activity? = front?.get()

    /** Test hook: the hint in the window now, or null. Main thread. */
    fun viewForTesting(): ShakeHintView? = view

    companion object {
        const val SHOW_DELAY_MS = 1_000L
        const val VISIBLE_MS = 4_000L
        private const val DAY_MS = 24 * 60 * 60 * 1_000L

        /**
         * Whether to fetch: no config for [destination], or one fetched a day ago or more. One
         * that says it was fetched in the future (the clock was set back since) is stale too.
         */
        fun isStale(saved: ShakeHintStore.Saved, destination: Destination, now: Long): Boolean {
            if (saved.configFor(destination) == null) return true
            return now - saved.fetchedAt !in 0 until DAY_MS
        }

        /**
         * Whether the hint may show again, [intervalDays] after it last did.
         *
         * - 0, or less, is every launch: once per process.
         * - Never shown is due.
         * - Shown in the future is due: the clock was set back since, and waiting for it to catch
         *   up could take years.
         */
        fun isDue(lastShownAt: Long?, now: Long, intervalDays: Int, shownThisProcess: Boolean): Boolean {
            if (intervalDays <= 0) return !shownThisProcess
            if (lastShownAt == null) return true
            val since = now - lastShownAt
            return since < 0 || since >= intervalDays * DAY_MS
        }
    }
}
