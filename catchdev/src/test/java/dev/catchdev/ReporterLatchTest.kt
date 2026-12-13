package dev.catchdev

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * One reporter at a time. A call of `presentReporter` holds a latch until its reporter has closed,
 * and a watchdog gives the latch back after eight seconds when no reporter came of the call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReporterLatchTest {
    class ShopActivity : HostActivity()

    @get:Rule
    val phone = Phone()

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    /**
     * A reporter is opened and closed. Just under eight seconds after it was asked for, another is
     * asked for, and while Android is still making that one, the first one's eight seconds are up.
     * Its watchdog used to free the latch then, and a second shake opened a reporter over the one
     * on its way.
     */
    @Test
    fun aWatchdogLeftFromAnEarlierReporterDoesNotLetASecondOpenOverTheNext() {
        phone.startSdk()
        val shop = phone.open(ShopActivity::class)
        phone.openTheReporterAndCancel { } // asked for at 0, and closed again
        pass(7_990)

        CatchDev.presentReporter() // asked for at 7.99 s: on its way, not created yet
        pass(0)
        assertEquals(ReporterActivity::class.java.name, shadowOf(shop).nextStartedActivity?.component?.className)
        pass(20) // 8.01 s: the first call's watchdog is due

        CatchDev.presentReporter() // a second shake
        pass(0)
        assertNull("a reporter over the one on its way", shadowOf(shop).nextStartedActivity)
    }

    /**
     * The same after a request that came to nothing (no screen was in front): its watchdog is
     * still due eight seconds on, and must leave alone the latch a later request holds.
     */
    @Test
    fun theWatchdogOfARequestThatCameToNothingLeavesTheNextRequestAlone() {
        phone.startSdk()
        CatchDev.presentReporter() // no screen yet: nothing opens
        pass(0)
        val shop = phone.open(ShopActivity::class)
        pass(7_990)

        CatchDev.presentReporter()
        pass(0)
        assertNotNull(shadowOf(shop).nextStartedActivity) // on its way
        pass(20) // the first request's eight seconds are up

        CatchDev.presentReporter()
        pass(0)
        assertNull("a reporter over the one on its way", shadowOf(shop).nextStartedActivity)
    }

    /** What the watchdog is for: a reporter that never came. Eight seconds later the next request opens one. */
    @Test
    fun aReporterThatNeverCameGivesTheLatchBackAfterEightSeconds() {
        phone.startSdk()
        val shop = phone.open(ShopActivity::class)
        CatchDev.presentReporter()
        pass(0)
        assertNotNull(shadowOf(shop).nextStartedActivity) // started, and Android never creates it

        pass(7_000)
        CatchDev.presentReporter()
        pass(0)
        assertNull("the first is still awaited", shadowOf(shop).nextStartedActivity)

        pass(1_100)
        CatchDev.presentReporter()
        pass(0)
        assertNotNull("after its eight seconds", shadowOf(shop).nextStartedActivity)
    }

    /** Once its reporter is there, a call's watchdog is taken back: nothing of it is left to fire later. */
    @Test
    fun theWatchdogIsTakenBackWhenItsReporterIsCreated() {
        phone.startSdk()
        phone.open(ShopActivity::class)
        val main = shadowOf(Looper.getMainLooper())
        pass(60_000) // nothing else is waiting on the main thread
        val before = main.nextScheduledTaskTime

        phone.openTheReporterAndCancel {
            assertEquals("nothing waits eight seconds on the main thread", before, main.nextScheduledTaskTime)
        }
    }

    /**
     * Android ends the app's process with the reporter open, and makes the reporter again when
     * the person comes back: a reporter nobody asked for in this process. It holds the latch like
     * any other, so a shake opens no second one over it; and gives it back when it closes.
     */
    @Test
    fun aReporterAndroidMadeAgainHoldsTheLatchUntilItCloses() {
        phone.startSdk()
        val shop = phone.open(ShopActivity::class)
        val reporter = Robolectric.buildActivity(ReporterActivity::class.java).setup() // no request came before it

        CatchDev.presentReporter()
        pass(0)
        assertNull("a second reporter over the one that is open", shadowOf(shop).nextStartedActivity)

        reporter.recreate() // the phone is turned: the reporter is made again, and is still open
        CatchDev.presentReporter()
        pass(0)
        assertNull("a second reporter over the one that was turned", shadowOf(shop).nextStartedActivity)

        reporter.get().finish()
        reporter.pause().stop().destroy()
        CatchDev.presentReporter()
        pass(0)
        assertNotNull("after it closed, the next request opens one", shadowOf(shop).nextStartedActivity)
    }

    /**
     * A reporter that Android creates after its request's eight seconds were up, when the next
     * request is already on its way. It is open, so nothing opens over it, also once the next
     * request's eight seconds are up; it leaves that request's watchdog alone; and when it has
     * closed, the next request opens a reporter.
     */
    @Test
    fun aReporterThatComesAfterItsEightSecondsHoldsTheLatchAndLeavesTheNextRequestsWatchdogAlone() {
        phone.startSdk()
        val shop = phone.open(ShopActivity::class)
        CatchDev.presentReporter()
        pass(0)
        val late = checkNotNull(shadowOf(shop).nextStartedActivity) // started, and Android takes its time
        pass(8_050) // its eight seconds are up

        CatchDev.presentReporter() // the next request
        pass(0)
        assertNotNull(shadowOf(shop).nextStartedActivity)
        val reporter = Robolectric.buildActivity(ReporterActivity::class.java, late).setup() // and now the first one comes
        assertNotNull("the next request's watchdog still waits", watchdog())

        pass(8_100) // the next request's eight seconds are up, and its reporter never came
        CatchDev.presentReporter()
        pass(0)
        assertNull("a reporter over the one that is open", shadowOf(shop).nextStartedActivity)

        reporter.get().finish()
        reporter.pause().stop().destroy()
        CatchDev.presentReporter()
        pass(0)
        assertNotNull("after it closed, the next request opens one", shadowOf(shop).nextStartedActivity)
    }

    /** A reporter cancels the watchdog of the request it came of, as before. */
    @Test
    fun aReporterTakesBackTheWatchdogOfItsOwnRequest() {
        phone.startSdk()
        phone.open(ShopActivity::class)
        phone.openTheReporterAndCancel { assertNull(watchdog()) }
    }

    private fun watchdog(): Any? =
        CatchDev::class.java.getDeclaredField("captureWatchdog").apply { isAccessible = true }.get(null)
}
