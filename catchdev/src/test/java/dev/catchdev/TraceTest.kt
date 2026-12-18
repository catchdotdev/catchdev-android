package dev.catchdev

import android.graphics.Bitmap
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * [CatchDev.traceparent]: the trace of the screen the user is on, in the format of W3C Trace
 * Context, for the app to send with its own requests. Each visit the trail of breadcrumbs takes
 * starts a trace; a report carries the trace of the screen it was written on, and each breadcrumb
 * the trace of its visit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 33])
class TraceTest {
    @get:Rule
    val phone = Phone()

    class MainActivity : HostActivity()
    class ProductActivity : HostActivity()

    // MARK: - The header

    @Test
    fun aTraceparentIsTheVersionTheTraceASpanAndTheFlags() {
        val sampled = CatchDev.traceparent()
        assertTrue(sampled, Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-01").matches(sampled))
        assertEquals(55, sampled.length)
        assertTrue(CatchDev.traceparent(sampled = true).endsWith("-01"))

        val unsampled = CatchDev.traceparent(sampled = false)
        assertTrue(unsampled, Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-00").matches(unsampled))
        assertEquals("the app's choice changes the flags alone", trace(sampled), trace(unsampled))
    }

    @Test
    fun idsAreLowercaseHexAndNeverAllZeros() {
        var draws = 0
        val drawnAgain = TraceIds.randomHex(16) { bytes ->
            draws++
            if (draws < 3) bytes.fill(0) else for (i in bytes.indices) bytes[i] = (0xA0 + i).toByte()
        }
        assertEquals("zeros are drawn again", 3, draws)
        assertEquals("a0a1a2a3a4a5a6a7a8a9aaabacadaeaf", drawnAgain)
        assertEquals("ff00ff00ff00ff00", TraceIds.randomHex(8) { for (i in it.indices) it[i] = if (i % 2 == 0) -1 else 0 })
        assertEquals("one byte that isn't zero is enough", "0000000000000001", TraceIds.randomHex(8) { it.fill(0); it[7] = 1 })

        repeat(1_000) {
            val trace = TraceIds.traceId()
            val span = TraceIds.spanId()
            assertTrue(trace, Regex("[0-9a-f]{32}").matches(trace) && trace != "0".repeat(32))
            assertTrue(span, Regex("[0-9a-f]{16}").matches(span) && span != "0".repeat(16))
        }
    }

    @Test
    fun eachCallHasANewSpanInTheSameTrace() {
        val headers = List(1_000) { CatchDev.traceparent() }
        assertEquals(setOf(trace(headers[0])), headers.map(::trace).toSet())
        assertEquals(1_000, headers.map { it.split("-")[2] }.toSet().size)
    }

    /** A request the app makes before it starts the SDK, in `Application.onCreate`, has a trace too. */
    @Test
    fun thereIsATraceBeforeStartAndStartKeepsIt() {
        val loaded = CatchDev.traceparent()
        assertTrue(loaded, Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-01").matches(loaded))

        phone.startSdk()
        assertEquals(trace(loaded), trace())
        phone.open(MainActivity::class)
        assertNotEquals("the first screen starts one", trace(loaded), trace())
    }

    // MARK: - When it changes

    @Test
    fun theTraceIsTheVisitsUntilTheTrailTakesAnother() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        val home = trace()

        CatchDev.setScreen("Home") // the same name again
        phone.goHomeAndComeBack()
        phone.rotate()
        phone.loseTheActivityAndComeBack {}
        assertEquals("the same visit", home, trace())

        CatchDev.setScreen("Cart")
        val cart = trace()
        assertNotEquals("a new name is a new visit", home, cart)

        phone.open(ProductActivity::class)
        val product = trace()
        assertNotEquals("a new screen is a new visit", cart, product)

        phone.back()
        val back = trace()
        assertEquals("coming back is a new visit", 4, setOf(home, cart, product, back).size)
        assertEquals(listOf("Home", "Cart", "ProductActivity", "Cart"), phone.report().trail)
    }

    @Test
    fun theReporterAndTheScreenToDrawOnStartNoTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        val cart = trace()

        phone.openTheReporterAndCancel {
            assertEquals(cart, trace())
            AnnotateBridge.input = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
            val drawing = Robolectric.buildActivity(AnnotateActivity::class.java).setup()
            assertEquals(cart, trace())
            drawing.pause().stop().destroy()
        }
        assertEquals("back from the reporter is the same visit", cart, trace())
    }

    @Test
    fun withAutomaticBreadcrumbsOffAScreenWithoutANameStartsNoTrace() {
        CatchDev.isAutomaticBreadcrumbsEnabled = false
        phone.startSdk()
        val before = trace()
        phone.open(MainActivity::class)
        assertEquals("the trail didn't take it", before, trace())

        CatchDev.setScreen("Cart")
        assertNotEquals("it took this one", before, trace())
    }

    @Test
    fun resetStartsANewTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Account") }
        val signedIn = trace()

        CatchDev.reset()
        val signedOut = trace()
        assertNotEquals(signedIn, signedOut)
        assertEquals("until the trail takes a visit", signedOut, trace())
    }

    /** It goes with a report, never with what Android keeps of a screen: a new process starts a trace of its own. */
    @Test
    fun theTraceIsNotInTheStateAScreenSaves() {
        phone.startSdk()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        CatchDev.setScreen("Cart")
        val state = Bundle()
        screen.saveInstanceState(state)

        val kept = flatten(state)
        assertTrue("it saved the screen's name", kept.any { it.contains("Cart") })
        assertTrue(kept.toString(), kept.none { it.contains(trace()) })
        screen.pause().stop().destroy()
    }

    // MARK: - What a report carries

    @Test
    fun aReportCarriesTheTraceOfTheScreenItWasWrittenOn() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        val cart = trace()

        var whenSent: String? = null
        val report = phone.report(whileOpen = {
            // The app moves on while the user writes: another of its screens comes up.
            val next = Robolectric.buildActivity(ProductActivity::class.java).setup()
            whenSent = trace()
            next.pause().stop().destroy()
        })
        assertNotEquals("the trace moved on meanwhile", cart, whenSent)
        assertEquals("Cart", report.screen)
        assertEquals(cart, report.traceId)
    }

    @Test
    fun eachBreadcrumbCarriesTheTraceOfItsVisit() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        val home = trace()
        CatchDev.setScreen("Cart")
        val cart = trace()
        phone.open(ProductActivity::class)
        val product = trace()

        val report = phone.report()
        assertEquals(listOf("Home", "Cart", "ProductActivity"), report.trail)
        assertEquals(listOf(home, cart, product), report.trailTraces)
        assertEquals(product, report.traceId)
    }

    // MARK: - Any thread

    @Test
    fun itCanBeCalledFromAnyThreadAtOnce() {
        phone.startSdk()
        phone.open(MainActivity::class)
        val failures = CopyOnWriteArrayList<Throwable>()
        val workers = List(4) { worker ->
            thread {
                runCatching {
                    repeat(5_000) { n ->
                        val header = CatchDev.traceparent(sampled = n % 2 == 0)
                        if (!Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]").matches(header)) throw AssertionError(header)
                        if (worker == 0 && n % 50 == 0) CatchDev.setScreen("Screen $n")
                        if (worker == 1 && n % 1_000 == 0) CatchDev.reset()
                    }
                }.onFailure { failures += it }
            }
        }
        while (workers.any { it.isAlive }) { // and activities come and go meanwhile
            phone.open(ProductActivity::class)
            phone.rotate()
            phone.back()
        }
        assertEquals(emptyList<Throwable>(), failures)

        CatchDev.setScreen("The last one")
        val last = trace()
        val report = phone.report()
        assertEquals(last, report.traceId)
        assertEquals(last, report.trailTraces.last())
    }

    // MARK: - Helpers

    /** The trace id in a `traceparent` value. */
    private fun trace(traceparent: String = CatchDev.traceparent()) = traceparent.split("-")[1]

    /** Every value in a saved state, nested ones too, as text. */
    private fun flatten(state: Bundle): List<String> =
        state.keySet().flatMap { key ->
            @Suppress("DEPRECATION")
            when (val value = state.get(key)) {
                is Bundle -> flatten(value)
                else -> listOf("$key=$value")
            }
        }
}
