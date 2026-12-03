package dev.catchdev

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * What the app's screens are called, and the trail of the ones the user visited.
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

    /** The screens keep their names. */
    @Synchronized
    fun clearTrail() = trail.clear()

    /** Test hook: as if no activity had been seen. */
    @Synchronized
    fun forgetForTesting() {
        screens.clear()
        waitingName = null
        trail.clear()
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

    /** Add the screen to the trail, unless it is already the last one there, under the same name. */
    private fun visit(screen: Screen) {
        val activity = screen.activity.get() ?: return
        val name = screen.name ?: if (recordsUnnamed) ScreenName.of(activity) else return
        val last = trail.lastOrNull()
        if (last?.screenId == screen.id && last.breadcrumb.screen == name) return
        trail.addLast(Visit(screen.id, Breadcrumb(name, Timestamps.now())))
        while (trail.size > CAPACITY) trail.removeFirst()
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
        }

    override fun onActivityStopped(activity: Activity) {}

    override fun onActivityDestroyed(activity: Activity) = on(activity) { screens.remove(it) }

    companion object {
        private const val CAPACITY = 20
        private const val ID_KEY = "dev.catchdev.screen.id"
        private const val NAME_KEY = "dev.catchdev.screen.name"

        /** Twenty of them still leave room for the app's own metadata in `meta`, which the backend drops whole above 16 KB. */
        private const val MAX_NAME_LENGTH = 200
    }
}
