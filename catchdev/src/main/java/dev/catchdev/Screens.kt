package dev.catchdev

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * What the app's screens are called, the trail of the ones the user visited, and the trace of the
 * visit the user is on ([traceId]).
 *
 * A screen is an activity. It is called what the app last said ([CatchDev.setScreen]), or else by
 * its automatic name ([ScreenName]). The app's name belongs to the activity: it is still there
 * when the user comes back to it, and it goes over, in the saved state, to the new activity the
 * system makes in its place (a rotation).
 *
 * The app may name a screen at any moment, from any thread. Which one it means is [front].
 */
internal class Screens : Application.ActivityLifecycleCallbacks {

    /** Holds its activity weakly: nothing here keeps one alive. */
    private class Screen(activity: Activity) {
        val activity = WeakReference(activity)

        /** Tells two activities of one class apart. The one made in place of another has the same. */
        var id: String = UUID.randomUUID().toString()

        /** The app's name for it, or null when it gave none. */
        var name: String? = null

        /** Whether it is resumed. Two can be, side by side. */
        var showing = false
    }

    private class Visit(val screenId: String, val breadcrumb: Breadcrumb)

    /** The activities there are, in the order they last came to the front. */
    private val screens = ArrayList<Screen>()

    /** A name given while there was no activity: the next one takes it. */
    private var waitingName: String? = null

    private val trail = ArrayDeque<Visit>()

    /**
     * The trace of the visit the user is on, which its breadcrumb carries and
     * [CatchDev.traceparent] hands out until the next. There is one from the moment the SDK is
     * loaded, and [clearTrail] starts another. While the trail is empty, the first [CatchDev.start]
     * starts one ([started]), and so does each of the app's activities that is made: the first
     * visit the trail takes keeps the last, since the requests its activity made before it was
     * resumed carried it, and the work the app did before (in a process Android started for a push
     * message, say) is left out. An activity Android makes again in place of one of this process
     * (a rotation) starts none, and with [recordsUnnamed] off no activity does: an activity is then
     * a screen only once the app names it. Each visit after the first starts one. A visit the trail
     * doesn't take starts none. Read without the lock, from any thread. Never written to disk, so a
     * new process starts a trace of its own.
     */
    @Volatile
    var traceId: String = TraceIds.traceId()
        private set

    /**
     * This process, as the state an activity saves names it. An activity made again from the state
     * of one of this process is the same screen (a rotation); one made from the state of one whose
     * process ended is the first screen of this one.
     */
    private var process = UUID.randomUUID().toString()

    /** Whether the trail also takes screens the app gave no name ([CatchDev.isAutomaticBreadcrumbsEnabled]). */
    @get:Synchronized
    @set:Synchronized
    var recordsUnnamed = true

    /** Name the screen in front; null or blank goes back to its automatic name. */
    @Synchronized
    fun setName(given: String?) {
        val name = given?.trim()?.capped(MAX_NAME_LENGTH)?.ifEmpty { null }
        val screen = front()
        if (screen == null) {
            waitingName = name
            return
        }
        screen.name = name
        if (screen.showing) visit(screen) // else it joins the trail when it does show
    }

    /** What a report sent from [activity] calls it. */
    fun nameOf(activity: Activity): String =
        synchronized(this) { find(activity)?.name } ?: ScreenName.of(activity)

    /** The last [CAPACITY] screens visited, oldest first. */
    @Synchronized
    fun trail(): List<Breadcrumb> = trail.map { it.breadcrumb }

    /**
     * [CatchDev.start] hooked into the app: the first call, which registered these callbacks. With
     * no visit yet, a trace starts. An app that calls it in its first activity's `onCreate`, after
     * `super.onCreate()`, has made that activity before the callbacks were there, and the requests
     * that follow are that screen's own. A later `start` starts none: one in that `onCreate`, when
     * the app called it in `Application.onCreate` too, would take the screen's first requests out
     * of its trace.
     */
    @Synchronized
    fun started() {
        if (trail.isEmpty()) traceId = TraceIds.traceId()
    }

    /** The screens keep their names. A new trace starts: no request from now on shares one with a visit before. */
    @Synchronized
    fun clearTrail() {
        trail.clear()
        traceId = TraceIds.traceId()
    }

    /** Test hook: as if no activity had been seen, in a new process. */
    @Synchronized
    fun forgetForTesting() {
        screens.clear()
        waitingName = null
        trail.clear()
        traceId = TraceIds.traceId()
        process = UUID.randomUUID().toString()
    }

    /**
     * The screen the app means when it names one: the last to come to the front, from the moment
     * it is being made. One that is finishing is passed over for the one it goes back to, which
     * may be handling its result already.
     */
    private fun front(): Screen? =
        screens.lastOrNull { it.activity.get()?.isFinishing == false } ?: screens.lastOrNull()

    private fun toFront(screen: Screen) {
        screens.remove(screen)
        screens.add(screen)
    }

    /**
     * Add the screen to the trail, unless it is already the last one there, under the same name.
     * A visit it adds starts a trace, unless it is the first: that one keeps the trace there is,
     * started as its activity was made (onActivityCreated).
     */
    private fun visit(screen: Screen) {
        val activity = screen.activity.get() ?: return
        val name = screen.name ?: if (recordsUnnamed) ScreenName.of(activity) else return
        val last = trail.lastOrNull()
        if (last?.screenId == screen.id && last.breadcrumb.screen == name) return
        val trace = if (trail.isEmpty()) traceId else TraceIds.traceId()
        trail.addLast(Visit(screen.id, Breadcrumb(name, Timestamps.now(), trace)))
        while (trail.size > CAPACITY) trail.removeFirst()
        traceId = trace
    }

    private fun find(activity: Activity): Screen? = screens.firstOrNull { it.activity.get() === activity }

    /**
     * Run [change] on the screen that [activity] is. The reporter's own activities are not screens
     * of the app's. One not heard of before is new, or was there before [CatchDev.start]: a name
     * that was waiting is for it.
     */
    private fun on(activity: Activity, change: (Screen) -> Unit) {
        if (activity is ReporterActivity || activity is AnnotateActivity) return
        synchronized(this) {
            val screen = find(activity) ?: Screen(activity).also {
                it.name = waitingName
                waitingName = null
                screens.add(0, it)
            }
            change(screen)
        }
    }

    /** Before `onCreate` itself, on Android 10 and later: a name given above `super.onCreate()` is its own too. */
    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) = on(activity, ::toFront)

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
        on(activity) { screen ->
            toFront(screen)
            savedInstanceState?.getString(ID_KEY)?.let { screen.id = it }
            // A name it has already was given since the state was saved.
            if (screen.name == null) screen.name = savedInstanceState?.getString(NAME_KEY)
            // The first screen since the SDK started or was reset is being made: what it asks
            // for from here on is in a trace of its own, which its visit keeps. Not one Android
            // makes again in place of one of this process (a rotation): it is the same screen, and
            // keeps the trace there is. Nor, with automatic breadcrumbs off, any activity: it is a
            // screen only once the app names it.
            val madeAgain = savedInstanceState?.getString(PROCESS_KEY) == process
            if (trail.isEmpty() && recordsUnnamed && !madeAgain) traceId = TraceIds.traceId()
        }

    /** The user is coming back to it. Its `onNewIntent`, or a result it asked for, comes before it is resumed. */
    override fun onActivityStarted(activity: Activity) =
        on(activity) { screen -> if (screens.none { it.showing }) toFront(screen) }

    override fun onActivityResumed(activity: Activity) =
        on(activity) { screen ->
            toFront(screen)
            screen.showing = true
            visit(screen)
        }

    override fun onActivityPaused(activity: Activity) =
        on(activity) { screen ->
            screen.showing = false
            // With two side by side, the other one is in front now.
            screens.lastOrNull { it.showing }?.let(::toFront)
        }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) =
        on(activity) { screen ->
            outState.putString(ID_KEY, screen.id)
            outState.putString(NAME_KEY, screen.name)
            outState.putString(PROCESS_KEY, process)
        }

    override fun onActivityStopped(activity: Activity) {}

    override fun onActivityDestroyed(activity: Activity) = on(activity) { screens.remove(it) }

    companion object {
        private const val CAPACITY = 20
        private const val ID_KEY = "dev.catchdev.screen.id"
        private const val NAME_KEY = "dev.catchdev.screen.name"
        private const val PROCESS_KEY = "dev.catchdev.screen.process"

        /**
         * Twenty of them with their trace ids, and twenty failed requests, take up to about 13 KB
         * of `meta`, which the backend drops whole above 16 KB: about 3 KB is left for the app's
         * own metadata, as the README says.
         */
        private const val MAX_NAME_LENGTH = 200
    }
}
