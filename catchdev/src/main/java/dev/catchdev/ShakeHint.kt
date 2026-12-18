package dev.catchdev

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Decides when the "Shake to Report" hint shows, and keeps its config fresh.
 *
 * **A notice, never a control.** It takes no touch and no focus ([ShakeHintView]): a tap where it
 * is reaches the app's view under it, and nothing opens the reporter from the hint.
 *
 * **Shown** about a second after an activity of the app's resumes (or when the first config arrives
 * while one is there, if that is later), for about four seconds, when all of this holds
 * ([Conditions], and what [ShakeHintStore] keeps): the SDK is started; shake to report and the hint
 * are both on, and the device can be shaken; a config has been fetched for this key and endpoint,
 * and says `enabled`; the hint is due ([isDue]); the reporter is not open; the activity is a screen
 * of the app's, not a dialog ([mayHost]); and its window has the focus. A window without it has
 * something over it, a dialog the app opened as the screen resumed (a consent, a rating): the hint
 * waits, and comes a second after the window has the focus again ([waitForTheFocus]).
 *
 * **Counted as shown** once it has been in place for [SEEN_MS] with its window focused. One that
 * its screen took away before that (a splash screen that moves on, a rotation), or that something
 * came over, was seen by nobody: it stays due and comes up on the next screen, or once its window
 * has the focus again. After [MAX_ATTEMPTS] such hints there are no more in this process.
 *
 * **The config** is fetched off the main thread, one request at a time, when there is none for
 * this key and endpoint or the one there is older than a day ([isStale]). It is asked for when
 * the app comes to the foreground (not at every screen), and at `start` when the app is there
 * already; never in the background, where no hint could show. After a request that failed, the same key and endpoint
 * are not asked again in this process for [RETRY_MS], or for as long as the answer's
 * `retry-after` asks, up to a day: what was fetched before stays in use meanwhile.
 *
 * **Never in a screenshot.** The hint is in the app's own window, which is what the reporter
 * takes a picture of. [whenGone] takes it out and waits until the window has been drawn without
 * it: a view that was removed is still on the screen, and in a copy of it, until then. When the
 * wait is given up before such a draw, [mayStillBeOnTheSurfaceOf] says so, and the picture is
 * made by drawing the window's views instead.
 *
 * **Nothing here may throw into the host app.** The hint is an extra. Whatever goes wrong while
 * it is built, shown or taken away (a host whose resources fail, a window in a state nobody
 * thought of) is caught, logged, and ends with no hint: see [guarded].
 *
 * Threads: what touches a view or [front] runs on the main thread, and says so. Disk and network
 * run on [background], never on the thread that calls `start`, and never while holding [lock],
 * which the main thread takes. The rest is guarded by [lock].
 */
internal class ShakeHint(
    /** What the SDK is set to now, or null when no hint may show: not started, or switched off. */
    private val conditions: () -> Conditions?,
) {
    class Conditions(
        val configuration: Configuration,
        val intervalDays: Int,
        val appearance: ReporterAppearance,
        /** The reporter is open, or on its way. */
        val reporterOpen: Boolean,
        /** One of the app's screens is started: the app is on screen. */
        val onScreen: Boolean = true,
    )

    /** A request for a config that failed at [at]: the same one is not made again for [waitMs]. */
    private class Failure(val at: Long, val waitMs: Long) {
        /** A clock set back since ends the wait: it could otherwise last years. */
        fun holdsAt(now: Long): Boolean = now >= at && now - at < waitMs
    }

    /** A config this process fetched and has not written to the file: it is being written, or could not be. */
    private class Fetched(val destination: Destination, val config: ShakeHintConfig, val at: Long)

    /** Wall-clock time: what "a day old" and "seven days ago" are measured by. A test's way in. */
    @Volatile
    var clock: () -> Long = System::currentTimeMillis

    /**
     * How long the hint stays once it has slid in, for someone who needs no longer
     * ([stayMs]). A test that has to tap it gives it longer.
     */
    @Volatile
    var visibleMs = VISIBLE_MS

    private val http = Http()

    /** Made when it is first used: `CatchDev` makes the hint as it loads, also in an app's unit tests, where Android's methods throw. */
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /**
     * The hint's own threads, which end when idle, so the SDK keeps none for a request made once
     * a day. Not the outbox's thread: a look at the hint's file would wait there behind an upload.
     */
    private val background = Executors.newCachedThreadPool { work ->
        Thread(work, "catchdev-shake-hint").apply { isDaemon = true }
    }

    private val lock = Any()
    private var context: Context? = null

    /** Made on a background thread: finding the file's directory reads the disk. */
    private var store: ShakeHintStore? = null
    private var refreshing = false
    private val failures = HashMap<Destination, Failure>()
    private var fetched: Fetched? = null

    /** When the hint was counted as shown, while the file does not say so: it is being written, or could not be. */
    private var shownAt: Long? = null

    /** With an interval of 0 the hint shows once per process, however often the app comes back. */
    private var shownThisProcess = false

    /** Hints of this process that nobody saw: taken away before they counted as shown, or failed. */
    private var attempts = 0

    // Main thread only.
    private var front: WeakReference<Activity>? = null
    private var resumedAt = 0L
    private var view: ShakeHintView? = null

    /** Whether [view] has been counted as shown. */
    private var counted = false

    /** How many hints have been counted as shown since `start`. */
    private var hintsCounted = 0
    private var pendingLook: Runnable? = null
    private val seen = Runnable {
        guarded("counting it as shown") {
            val shown = view ?: return@guarded
            val activity = shown.context as? Activity
            if (activity != null && activity.hasWindowFocus()) {
                countAsShown()
            } else {
                // Something came over it before anyone could read it: it goes, uncounted, and
                // comes back once the window has the focus again.
                remove()
                if (activity != null) waitForTheFocus(activity)
            }
        }
    }
    private val hide = Runnable {
        guarded("hiding") {
            val shown = view ?: return@guarded
            // It stayed its whole time, however short a test made that: counted, unless it was
            // covered meanwhile.
            if ((shown.context as? Activity)?.hasWindowFocus() == true) countAsShown()
            shown.slideOut { guarded("hiding") { remove() } }
        }
    }

    /** The window waited on to get the focus back, and the listener that waits. */
    private var awaitingFocus: Pair<WeakReference<View>, ViewTreeObserver.OnWindowFocusChangeListener>? = null
    private var settling = false

    /** How many hints have been taken away. What was set going for an earlier one does nothing. */
    private var removals = 0

    /** The window a hint left and that has not been drawn since: its surface may still show it. */
    private var stale: WeakReference<View>? = null

    /** The window watched for its next draw, and the listener that watches. */
    private var watching: Pair<WeakReference<View>, ViewTreeObserver.OnDrawListener>? = null
    private val settleAnyway = Runnable { settled() }
    private val waitingForItGone = ArrayList<() -> Unit>()

    /** `start` was called. [context] is where the hint's file is; nothing is read here. */
    fun started(context: Context) = synchronized(lock) {
        this.context = context
        store = null
    }

    /**
     * Fetch the config if there is none for the current key and endpoint, or it is a day old.
     * From any thread. Does nothing while a fetch is under way, or within the wait after one
     * that failed.
     */
    fun refresh() {
        try {
            val asked = conditions() ?: return
            val destination = asked.configuration.destination
            val now = clock()
            synchronized(lock) {
                if (context == null || refreshing) return
                if (failures[destination]?.holdsAt(now) == true) return
                refreshing = true
            }
            val began = inBackground {
                try {
                    val store = store()
                    if (store != null && isStale(known(store), destination, clock())) {
                        val config = ShakeHintConfig.fetch(http, asked.configuration)
                        val at = clock()
                        val answer = Fetched(destination, config, at)
                        synchronized(lock) {
                            fetched = answer
                            failures.remove(destination)
                        }
                        // Written, the file says it. Not written (a full disk), memory goes on saying it.
                        if (store.saveConfig(destination, config, at)) {
                            synchronized(lock) { if (fetched === answer) fetched = null }
                        }
                        CatchDev.log("shake hint: fetched its config (enabled: ${config.enabled})")
                    }
                } catch (error: Throwable) {
                    val wait = waitAfter(error)
                    synchronized(lock) {
                        if (failures.size >= MAX_FAILURES_KEPT) failures.clear()
                        failures[destination] = Failure(clock(), wait)
                    }
                    CatchDev.log(
                        "shake hint: its config could not be fetched (${failureKind(error)}); " +
                            "not asking again for ${wait / 60_000} minutes",
                    )
                } finally {
                    synchronized(lock) { refreshing = false }
                }
                // `start` switched to another key or endpoint meanwhile: that one has had no turn.
                // It gets one now while the app is on screen. An app that has left the screen
                // meanwhile asks when it is back: nothing is asked for in the background.
                val current = conditions()
                if (current != null && current.configuration.destination != destination) {
                    if (current.onScreen) refresh()
                } else {
                    main.post { guarded("looking") { lookSoon() } }
                }
            }
            if (!began) synchronized(lock) { refreshing = false }
        } catch (error: Throwable) {
            CatchDev.log("shake hint: refreshing failed (${error.javaClass.simpleName})")
        }
    }

    /** Main thread: [activity], one of the app's, came to the front. */
    fun resumed(activity: Activity) = guarded("a screen coming to the front") {
        // With two of the app's screens side by side, a look may be waiting for the other one.
        // This screen's second is its own.
        if (front?.get() !== activity) dropPendingLook()
        front = WeakReference(activity)
        resumedAt = SystemClock.uptimeMillis()
        lookSoon()
    }

    /** Main thread: [activity] left the front, or is gone. The hint goes with it, at once. */
    fun left(activity: Activity) = guarded("a screen leaving") {
        // A screen beside the one in front may be the one waiting for the focus: it waits no more,
        // and nothing of the SDK's keeps it once it is gone.
        if (awaitingFocus?.first?.get() === activity.window?.decorView) stopWaitingForTheFocus()
        // With two of the app's screens side by side, the hint may be in the one that is not [front].
        if (view?.context === activity) remove()
        if (front?.get() !== activity) return@guarded
        front = null
        dropPendingLook()
        stopWaitingForTheFocus()
        remove()
    }

    private fun dropPendingLook() {
        pendingLook?.let(main::removeCallbacks)
        pendingLook = null
    }

    /**
     * Main thread: [activity] is in front, and its window has not the focus: a dialog or the
     * system's shade is over it, and nobody can read or reach the hint. Look again a second after
     * the window gets the focus back.
     */
    private fun waitForTheFocus(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        if (awaitingFocus?.first?.get() === decor) return
        stopWaitingForTheFocus()
        val screen = WeakReference(activity) // the SDK keeps the listener: it must not keep the screen
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            guarded("the window getting the focus") {
                val waiting = screen.get()
                if (!focused || waiting == null || front?.get() !== waiting) return@guarded
                stopWaitingForTheFocus() // the observer's list is a copy while it calls: safe here
                resumedAt = SystemClock.uptimeMillis() // a second from now, as from a screen just opened
                lookSoon()
            }
        }
        decor.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        awaitingFocus = WeakReference(decor) to listener
    }

    private fun stopWaitingForTheFocus() {
        val (window, listener) = awaitingFocus ?: return
        awaitingFocus = null
        try {
            window.get()?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(listener)
        } catch (error: Throwable) {
            CatchDev.log("shake hint: ${error.javaClass.simpleName}")
        }
    }

    /**
     * Main thread: take the hint out now, with no animation. Used when it is switched off, too.
     * Never throws: this is also what a failure anywhere else ends with.
     */
    fun remove() {
        try {
            main.removeCallbacks(hide)
            main.removeCallbacks(seen)
            val shown = view ?: return
            view = null
            if (!counted) synchronized(lock) { attempts++ } // nobody saw it
            settling = true
            val window = shown.rootView // before it leaves: the window's root, which it is a child of
            try {
                shown.detach()
            } catch (error: Throwable) {
                CatchDev.log("shake hint: taking it away failed (${error.javaClass.simpleName})")
            }
            if (shown.parent != null) {
                // It is in the window still. It must not be drawn again, whatever else: the
                // reporter's picture is of this window.
                try {
                    shown.visibility = View.GONE
                    (shown.parent as? ViewGroup)?.removeView(shown)
                } catch (error: Throwable) {
                    CatchDev.log("shake hint: it could not be taken out of its window (${error.javaClass.simpleName})")
                }
            }
            try {
                // Frames stop coming while the display is off, and an app can hold its window's
                // drawing back. Whoever waits is not kept for either.
                // Asynchronous: a window that waits to be drawn holds back the main thread's
                // ordinary messages until its frame, which is the very thing that is not coming.
                main.sendMessageDelayed(Message.obtain(main, settleAnyway).apply { isAsynchronous = true }, SETTLE_AT_MOST_MS)
                watchForADrawWithoutIt(window)
            } catch (error: Throwable) {
                settled()
            }
        } catch (error: Throwable) {
            CatchDev.log("shake hint: taking it away failed (${error.javaClass.simpleName})")
        }
    }

    /**
     * Main thread: the hint has just left [window]. What is on the screen, and so what a copy of
     * the window's surface gets, shows it until the window has been DRAWN again and that drawing
     * has reached the surface. A frame is not a draw: an app can hold its window's drawing back
     * for as long as it likes (an `OnPreDrawListener` that answers false, as apps do to keep a
     * splash screen up), and frames go by all the while.
     *
     * So: watch for the window's next draw, then let one more frame begin, by which time that
     * drawing has been handed over. Until then [mayStillBeOnTheSurfaceOf] says so, also after
     * the wait was given up.
     */
    private fun watchForADrawWithoutIt(window: View) {
        stopWatching()
        val removal = ++removals
        val frames = Choreographer.getInstance()
        var drawn = false
        val listener = ViewTreeObserver.OnDrawListener {
            if (drawn || removal != removals) return@OnDrawListener
            drawn = true
            try {
                frames.postFrameCallback {
                    if (removal != removals) return@postFrameCallback
                    stale = null
                    stopWatching()
                    settled()
                }
            } catch (error: Throwable) {
                // No frame to wait for: the surface goes on counting as showing the hint.
            }
        }
        try {
            window.viewTreeObserver.addOnDrawListener(listener)
        } catch (error: Throwable) {
            // The window is being drawn this moment, and takes no listener meanwhile. Nothing
            // would ever say it was drawn again, so nothing is marked: two frames, as that draw
            // and the next go by, and whoever waits goes on.
            frames.postFrameCallback { frames.postFrameCallback { if (removal == removals) settled() } }
            return
        }
        // Marked only now that something watches for the draw that takes the mark away.
        stale = WeakReference(window)
        watching = WeakReference(window) to listener
        window.invalidate() // a draw is due anyway, the hint having left; this makes sure one is asked for
    }

    /** Main thread: stop watching for a draw. Not from inside a draw: Android refuses that. */
    private fun stopWatching() {
        val (window, listener) = watching ?: return
        watching = null
        try {
            window.get()?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnDrawListener(listener)
        } catch (error: Throwable) {
            CatchDev.log("shake hint: ${error.javaClass.simpleName}")
        }
    }

    /**
     * Main thread: whether what is on the screen of [activity]'s window may still show a hint that
     * has left it: the window has not been drawn since. A picture of that window must then be
     * made by drawing its views, which the hint is no longer one of, and not by copying its
     * surface.
     */
    fun mayStillBeOnTheSurfaceOf(activity: Activity): Boolean {
        val window = stale?.get() ?: return false
        return try {
            activity.window?.decorView === window
        } catch (error: Throwable) {
            true
        }
    }

    /** The window has been drawn without the hint, or the wait for that is given up: whoever waited goes on. */
    private fun settled() {
        if (!settling) return
        main.removeCallbacks(settleAnyway)
        settling = false
        val waiting = waitingForItGone.toList()
        waitingForItGone.clear()
        for (action in waiting) {
            try {
                action()
            } catch (error: Throwable) {
                CatchDev.log("shake hint: what waited for it to be gone failed (${error.javaClass.simpleName})")
            }
        }
    }

    /**
     * Main thread: run [action] once the hint is out of the window and out of what is drawn of it.
     * At once when no hint was showing. A hint that was showing counts as shown: the reporter is
     * opening, which is all the hint was there to say.
     */
    fun whenGone(action: () -> Unit) {
        guarded("making way for the reporter") { if (view != null) countAsShown() }
        remove()
        if (settling) waitingForItGone += action else action()
    }

    /**
     * Main thread: look whether to show the hint, once [SHOW_DELAY_MS] have passed since the
     * screen came to the front, unless that is arranged or it shows. When a config arrives later
     * than that, the look is at once: the second is counted from the screen, not from the answer.
     */
    private fun lookSoon() {
        if (pendingLook != null || view != null || front?.get() == null) return
        val look = Runnable {
            pendingLook = null
            guarded("looking") { look() }
        }
        pendingLook = look
        val inFrontFor = SystemClock.uptimeMillis() - resumedAt
        main.postDelayed(look, (SHOW_DELAY_MS - inFrontFor).coerceIn(0, SHOW_DELAY_MS))
    }

    private fun look() {
        if (view != null) return // one hint at a time, and the one that shows is not looked past
        val activity = front?.get() ?: return
        val now = conditions() ?: return
        if (now.reporterOpen || !mayHost(activity)) return
        if (!activity.hasWindowFocus()) return waitForTheFocus(activity)
        val countedBefore = hintsCounted
        inBackground {
            val store = store() ?: return@inBackground
            val saved = known(store)
            val config = saved.configFor(now.configuration.destination)
            val (shownBefore, tried) = synchronized(lock) { shownThisProcess to attempts }
            if (config?.enabled == true &&
                tried < MAX_ATTEMPTS &&
                isDue(saved.lastShownAt, clock(), now.intervalDays, shownBefore)
            ) {
                main.post { guarded("showing") { show(activity, config, countedBefore) } }
            }
        }
    }

    /**
     * Main thread. Things may have changed since [look] read the file: look again at what is in
     * memory. A hint counted as shown meanwhile ([countedBefore] is how many had been when the
     * look began) is one of them: this one is no longer due.
     */
    private fun show(activity: Activity, config: ShakeHintConfig, countedBefore: Int) {
        val now = conditions() ?: return
        if (now.reporterOpen || view != null || front?.get() !== activity || !mayHost(activity)) return
        if (!activity.hasWindowFocus()) return waitForTheFocus(activity)
        if (hintsCounted != countedBefore) return
        if (synchronized(lock) { attempts } >= MAX_ATTEMPTS) return
        var hint: ShakeHintView? = null
        try {
            hint = ShakeHintView(activity, ReporterColors.darkFor(activity, now.appearance))
            val stay = stayMs(activity)
            if (!hint.attach(activity, stay)) return
            view = hint
            counted = false
            main.postDelayed(seen, ShakeHintView.SLIDE_MS + SEEN_MS)
            main.postDelayed(hide, ShakeHintView.SLIDE_MS + stay)
            CatchDev.log("shake hint: shown")
        } catch (error: Throwable) {
            if (view == null) {
                // A hint that could not be built is a try all the same: a screen that fails once fails again.
                synchronized(lock) { attempts++ }
                try {
                    hint?.detach()
                } catch (again: Throwable) {
                    // It is not in the window, or can't be taken out: nothing more to do.
                }
            }
            throw error // to [guarded], which logs it and takes away what is there
        }
    }

    /** Main thread: the hint that shows was seen. From now it is not due before the interval has passed. */
    private fun countAsShown() {
        if (counted) return
        counted = true
        hintsCounted++
        val at = clock()
        synchronized(lock) {
            shownThisProcess = true
            shownAt = at
        }
        inBackground {
            // Written, the file says it. Not written (a full disk), memory goes on saying it.
            if (store()?.saveShown(at) == true) synchronized(lock) { if (shownAt == at) shownAt = null }
        }
    }

    /**
     * How long the hint stays: [visibleMs], or longer for someone who has told Android they need
     * longer to read and to reach a control (Settings, Accessibility, Time to take action, which
     * TalkBack and Switch Access users set). Android 10 and later.
     */
    private fun stayMs(context: Context): Long {
        val usual = visibleMs
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return usual
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return usual
        val content = AccessibilityManager.FLAG_CONTENT_ICONS or
            AccessibilityManager.FLAG_CONTENT_TEXT or
            AccessibilityManager.FLAG_CONTENT_CONTROLS
        val recommended = manager.getRecommendedTimeoutMillis(usual.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), content)
        return recommended.toLong().coerceAtLeast(usual)
    }

    /**
     * What is known now: the file, with what this process has not written to it. On a background
     * thread.
     */
    private fun known(store: ShakeHintStore): ShakeHintStore.Saved {
        // Memory first: what leaves memory meanwhile has been written, and is in the file read after.
        val (memory, shownInMemory) = synchronized(lock) { fetched to shownAt }
        val file = store.read()
        val shown = listOfNotNull(file.lastShownAt, shownInMemory).maxOrNull()
        return if (memory != null) {
            ShakeHintStore.Saved(memory.destination, memory.at, memory.config, shown)
        } else {
            ShakeHintStore.Saved(file.destination, file.fetchedAt, file.config, shown)
        }
    }

    /** On a background thread: the hint's file, or null before `start`. Holds no lock while it looks for it. */
    private fun store(): ShakeHintStore? {
        val (made, from) = synchronized(lock) { store to context }
        if (made != null) return made
        // Finding the file's directory reads the disk, and can take long. Not under [lock]: the
        // main thread takes it, and would wait for the disk with whoever holds it.
        val found = ShakeHintStore(ShakeHintStore.file(from ?: return null))
        return synchronized(lock) {
            if (context !== from) found else store ?: found.also { store = it }
        }
    }

    /**
     * Main thread: run [body]; whatever it throws ends here, with the hint taken away. A hint
     * that fails must cost the host app nothing but the hint.
     */
    private inline fun guarded(doing: String, body: () -> Unit) {
        try {
            body()
        } catch (error: Throwable) {
            CatchDev.log("shake hint: $doing failed (${error.javaClass.simpleName}); no hint")
            remove()
        }
    }

    /** On a background thread. Nothing it throws may reach the host app. False when no thread took it. */
    private fun inBackground(work: () -> Unit): Boolean {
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
            return true
        } catch (error: Throwable) {
            busy.decrementAndGet()
            CatchDev.log("shake hint: ${error.javaClass.simpleName}")
            return false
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

    /** Test hook: whether no background work is under way. */
    fun isIdleForTesting(): Boolean = busy.get() == 0

    /** Test hook: as in a new process, before `start`. The file stays. On the main thread. */
    fun forgetForTesting() {
        front = null
        view = null
        dropPendingLook()
        hintsCounted = 0
        settling = false
        stopWatching()
        stopWaitingForTheFocus()
        stale = null
        removals++
        waitingForItGone.clear()
        synchronized(lock) {
            context = null
            store = null
            failures.clear()
            fetched = null
            shownAt = null
            shownThisProcess = false
            attempts = 0
        }
    }

    /** Test hook: the activity the hint takes to be in front, or null. Main thread. */
    fun frontForTesting(): Activity? = front?.get()

    /** Test hook: the hint in the window now, or null. Main thread. */
    fun viewForTesting(): ShakeHintView? = view

    companion object {
        const val SHOW_DELAY_MS = 1_000L
        const val VISIBLE_MS = 3_260L

        /** How long a hint has to be in place before it counts as shown. */
        const val SEEN_MS = 1_000L

        /** After this many hints that nobody saw, a process puts up no more. */
        const val MAX_ATTEMPTS = 3

        /** After a request that failed, how long before the next, when the answer asks for no longer. */
        const val RETRY_MS = 60 * 60 * 1_000L
        private const val DAY_MS = 24 * 60 * 60 * 1_000L
        private const val MAX_FAILURES_KEPT = 8

        /** Two frames are some 30 ms. The reporter waits no longer than this for them. */
        private const val SETTLE_AT_MOST_MS = 500L

        /**
         * Whether [activity] is a screen the hint may be put on: one of the app's, that fills its
         * window. A dialog-themed activity is a small floating window, and its bottom corner is
         * where its buttons are.
         */
        fun mayHost(activity: Activity): Boolean {
            if (activity is ReporterActivity || activity is AnnotateActivity) return false
            val window = activity.window ?: return false
            return !window.isFloating
        }

        /**
         * How long to leave the backend alone after [error]: [RETRY_MS], or what its `retry-after`
         * asks in whole seconds when that is longer, and never more than a day.
         */
        fun waitAfter(error: Throwable): Long {
            val header = (error as? CatchDevError.Server)?.retryAfter?.trim().orEmpty()
            val asked =
                if (header.isEmpty() || header.any { it !in '0'..'9' }) {
                    0
                } else {
                    (header.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(DAY_MS / 1_000) * 1_000
                }
            return asked.coerceIn(RETRY_MS, DAY_MS)
        }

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
