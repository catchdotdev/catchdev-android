package dev.catchdev

import android.graphics.Bitmap
import android.os.Bundle
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    /**
     * A request the app makes before it starts the SDK, in `Application.onCreate`, has a trace too.
     * The first screen makes its first requests in `onCreate`, before it is resumed and the trail
     * takes it: they carry a trace started as it was made, which the screen keeps, so a report
     * from it is linked to them. What the app did before, such as work in a process Android started
     * for a push message, is in the other trace, and is linked to no screen.
     */
    @Test
    fun thereIsATraceBeforeStartAndTheFirstScreenHasOneFromWhenItWasMade() {
        val loaded = CatchDev.traceparent()
        assertTrue(loaded, Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-01").matches(loaded))

        phone.startSdk()
        val started = trace()
        assertNotEquals("start begins one, with no screen yet", trace(loaded), started)
        var asItWasMade: String? = null
        phone.open(MainActivity::class) { asItWasMade = trace() }
        assertNotEquals("the screen's own, not the work before it", started, asItWasMade)
        assertNotEquals(trace(loaded), asItWasMade)
        assertEquals("its visit keeps the one its requests carried", asItWasMade, trace())

        phone.open(ProductActivity::class)
        assertNotEquals("the next starts one", asItWasMade, trace())
        assertEquals(listOf(asItWasMade, trace()), phone.report().trailTraces)
    }

    /**
     * An app may start the SDK in its first activity's `onCreate`, after `super.onCreate()`: Android
     * has told the SDK's callbacks that the activity was made before they were registered. The
     * trace `start` begins is that screen's own: its requests after `start` carry it, its visit
     * keeps it, and a push message's request before it is in another.
     */
    @Test
    fun aScreenThatStartsTheSdkInItsOnCreateHasATraceOfItsOwn() {
        val pushMessage = CatchDev.traceparent()
        var asItWasMade: String? = null
        phone.open(MainActivity::class) {
            phone.startSdk(this)
            asItWasMade = trace()
        }
        assertNotEquals(trace(pushMessage), asItWasMade)
        assertEquals("its visit keeps it", asItWasMade, trace())
        assertEquals(listOf(asItWasMade), phone.report().trailTraces)
    }

    /**
     * An app that starts the SDK in `Application.onCreate` may call `start` again in its first
     * screen's `onCreate`, to switch keys say: the screen keeps the trace it was made with, which
     * its requests before that call carried.
     */
    @Test
    fun aSecondStartInTheFirstScreensOnCreateKeepsItsTrace() {
        phone.startSdk()
        var before: String? = null
        var after: String? = null
        phone.open(MainActivity::class) {
            before = trace()
            phone.startSdk(this, key = "ck_other_key")
            after = trace()
        }
        assertEquals(before, after)
        assertEquals("its visit keeps it", before, trace())
        assertEquals(listOf(before), phone.report().trailTraces)
    }

    /** A second `start`, with screens visited, starts no trace: the screen showing keeps its own. */
    @Test
    fun startingAgainWithAScreenShowingKeepsItsTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        val cart = trace()
        phone.startSdk(key = "ck_other_key")
        assertEquals(cart, trace())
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

    /** With the trail empty after a reset, the reporter is still none of the app's screens: it starts no trace. */
    @Test
    fun afterAResetTheReporterStartsNoTraceEither() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Account") }
        CatchDev.reset()
        val signedOut = trace()

        phone.openTheReporterAndCancel {
            assertEquals(signedOut, trace())
            AnnotateBridge.input = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
            val drawing = Robolectric.buildActivity(AnnotateActivity::class.java).setup()
            assertEquals(signedOut, trace())
            drawing.pause().stop().destroy()
        }
        assertEquals("the screen it was opened on is the first visit, and keeps it", signedOut, trace())
    }

    /**
     * With automatic breadcrumbs off, an activity is a screen only once the app names it, as in an
     * app of one activity whose screens are fragments or Compose destinations. The activities made
     * before the first named screen start no trace, made again or not: they share the one `start`
     * began, and the first named visit keeps it. A report from the screen the user went back to
     * carries the trace its own requests did.
     */
    @Test
    fun withAutomaticBreadcrumbsOffNoActivityStartsATraceUntilAScreenIsNamed() {
        CatchDev.isAutomaticBreadcrumbsEnabled = false
        phone.startSdk()
        val started = trace()
        var main: String? = null
        phone.open(MainActivity::class) { main = trace() }
        var product: String? = null
        phone.open(ProductActivity::class) { product = trace() }
        phone.rotate()
        phone.back()
        assertEquals(listOf(started, started, started), listOf(main, product, trace()))

        CatchDev.setScreen("Cart")
        assertEquals("the first named visit keeps it", started, trace())
        assertEquals(listOf(started), phone.report().trailTraces)
    }

    @Test
    fun withAutomaticBreadcrumbsOffAScreenWithoutANameStartsNoTrace() {
        CatchDev.isAutomaticBreadcrumbsEnabled = false
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        val home = trace()
        phone.open(ProductActivity::class)
        assertEquals("the trail didn't take it", home, trace())

        CatchDev.setScreen("Cart")
        assertNotEquals("it took this one", home, trace())
        assertEquals(listOf("Home", "Cart"), phone.report().trail)
    }

    @Test
    fun resetStartsANewTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Account") }
        val signedIn = trace()

        CatchDev.reset()
        val signedOut = trace()
        assertNotEquals(signedIn, signedOut)
        assertEquals(signedOut, trace())

        // The same screen, back from the background, is the first visit: it keeps that trace,
        // which its requests since the reset carried. The visit after it starts another.
        phone.goHomeAndComeBack()
        assertEquals(signedOut, trace())
        CatchDev.setScreen("Sign in")
        assertNotEquals(signedOut, trace())
    }

    /**
     * A rotation after a reset starts no trace, and neither does an activity Android closed in the
     * background and makes again: it is the same screen, and its first visit keeps the reset's
     * trace, which its requests since the reset carried.
     */
    @Test
    fun aScreenMadeAgainAfterAResetKeepsItsTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Account") }
        CatchDev.reset()
        val signedOut = trace()
        phone.rotate()
        assertEquals(signedOut, trace())
        assertEquals(listOf(signedOut), phone.report().trailTraces)

        CatchDev.reset()
        val again = trace()
        phone.loseTheActivityAndComeBack {}
        assertEquals(again, trace())
    }

    /**
     * Android makes the screen again in a new process, after the old one ended in the background. It
     * is the first screen of this process, and starts a trace of its own: the requests the process
     * made before it showed, for a push message say, are in another.
     */
    @Test
    fun aScreenMadeAgainInANewProcessStartsATraceOfItsOwn() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        var pushMessage: String? = null
        phone.loseTheActivityAndComeBack {
            CatchDev.stopForTesting()
            phone.startSdk()
            pushMessage = trace()
        }
        assertNotEquals(pushMessage, trace())
        assertEquals(listOf(trace()), phone.report().trailTraces)
    }

    /** A screen made while the trail is empty, after a reset, has a trace from when it was made. */
    @Test
    fun aScreenMadeAfterAResetHasATraceFromWhenItWasMade() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Account") }
        CatchDev.reset()
        val signedOut = trace()

        var asItWasMade: String? = null
        phone.open(ProductActivity::class) { asItWasMade = trace() }
        assertNotEquals(signedOut, asItWasMade)
        assertEquals(asItWasMade, trace())
        assertEquals(listOf(asItWasMade), phone.report().trailTraces)
    }

    /**
     * It goes with a report, never with what Android keeps of the app's screens: a new process
     * starts a trace of its own. (The reporter keeps the one it was opened in, for a reporter
     * that Android makes again in the same process: see below.)
     */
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

    /**
     * The trace of a screen leads to the server's errors from that visit, so it says as much about
     * where the user was as the screen's name: a report that leaves the screen out leaves its trace
     * out too. The breadcrumbs keep theirs.
     */
    @Test
    fun aReportThatLeavesTheScreenOutLeavesItsTraceOut() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        val cart = trace()

        val withTheScreen = submitFromHere(excluded = emptySet())
        assertEquals("Cart", field(withTheScreen, "screenName"))
        assertEquals(cart, field(withTheScreen, "traceId"))

        val withoutIt = submitFromHere(excluded = setOf(DiagnosticId.SCREEN))
        assertNull(field(withoutIt, "screenName"))
        assertNull(field(withoutIt, "traceId"))
        val crumbs = JSONObject(field(withoutIt, "meta")!!).getJSONArray("catchdev.breadcrumbs")
        assertEquals(listOf(cart), List(crumbs.length()) { crumbs.getJSONObject(it).getString("traceId") })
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

    // MARK: - A reporter that is open

    /**
     * The app signs the user out while the reporter is open: the report is not linked to the
     * requests of the user before. A reporter opened after the reset carries its screen's trace.
     */
    @Test
    fun aReporterOpenAcrossAResetSendsNoTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Account") }

        val signedOut = phone.report(whileOpen = { CatchDev.reset() })
        assertEquals("the screen keeps its name", "Account", signedOut.screen)
        assertNull(signedOut.traceId)

        val next = trace()
        assertEquals(next, phone.report().traceId)
    }

    /**
     * Android makes the reporter again in the same process, with Don't keep activities on or after
     * a configuration change it doesn't handle itself. The report names the screen, and carries the
     * trace, that the reporter was opened on.
     */
    @Test
    fun aReporterRebuiltInTheSameProcessKeepsItsScreenAndTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        val cart = trace()

        val report = phone.report(whileOpen = phone::rebuildTheReporter)
        assertEquals("Cart", report.screen)
        assertEquals(cart, report.traceId)
    }

    /** A reset before Android makes the reporter again takes its trace away. The screen keeps its name. */
    @Test
    fun aReporterRebuiltAfterAResetSendsNoTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Account") }

        val report = phone.report(whileOpen = {
            CatchDev.reset()
            phone.rebuildTheReporter()
        })
        assertEquals("Account", report.screen)
        assertNull(report.traceId)
    }

    /**
     * Android makes the reporter again in a new process, after the app's process ended in the
     * background. The report names the screen it was opened on, and goes without a trace: a reset
     * in the process that ended can't be known.
     */
    @Test
    fun aReporterInANewProcessNamesItsScreenAndSendsNoTrace() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }

        val report = phone.report(whileOpen = { phone.loseTheProcessUnderTheReporter() })
        assertEquals("Cart", report.screen)
        assertNull(report.traceId)
    }

    /**
     * The user leaves the app with the reporter open, the app signs them out in the background,
     * and Android ends the process. The report sent from the new process is not linked to the
     * requests of the user before.
     */
    @Test
    fun aResetAfterTheReporterSavedItsStateTakesTheTraceAway() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Account") }

        val report = phone.report(whileOpen = {
            phone.loseTheProcessUnderTheReporter(beforeItEnds = { CatchDev.reset() })
        })
        assertEquals("Account", report.screen)
        assertNull(report.traceId)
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

    /**
     * Send a report as the reporter does, opened on the screen in front with nothing left out but
     * [excluded], and return the multipart body the backend got.
     */
    private fun submitFromHere(excluded: Set<DiagnosticId>): String {
        phone.server.enqueue(MockResponse().setBody("{\"id\":\"fb_1\"}"))
        val sent = CountDownLatch(1)
        CatchDev.submit(
            message = "From here", screenName = "Cart", trace = CatchDev.traceForReporter(), excluded = excluded,
        ) { sent.countDown() }
        assertTrue("it was sent", sent.await(10, TimeUnit.SECONDS))
        return phone.server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
    }

    /** One text field of a multipart body, or null when it has no such field. */
    private fun field(body: String, name: String): String? {
        val marker = "name=\"$name\"\r\n\r\n"
        if (!body.contains(marker)) return null
        return body.substringAfter(marker).substringBefore("\r\n")
    }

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
