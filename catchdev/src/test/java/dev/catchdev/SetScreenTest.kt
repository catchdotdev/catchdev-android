package dev.catchdev

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * [CatchDev.setScreen]: which screen a report says it is from, and which came before it.
 *
 * Every test is a user going through an app, and reads the answer off a report sent from the
 * screen they end on. What is hard is the timing: an app names a screen while Android is still
 * bringing it up, or after it has gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 33])
class SetScreenTest {
    @get:Rule
    val phone = Phone()

    class MainActivity : HostActivity()
    class ProductActivity : HostActivity()
    class PaymentActivity : HostActivity()
    class ThanksActivity : HostActivity()
    class SplashActivity : HostActivity()

    // MARK: - The name, and the trail

    /** One activity that shows every screen of the app, as with Compose or fragments. */
    @Test
    fun aReportIsFromTheScreenTheAppNamedLastAndTheTrailHasThemAll() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        CatchDev.setScreen("Product")
        CatchDev.setScreen("Cart")

        assertReport("Cart", "Home", "Product", "Cart")
    }

    /** Compose recomposes, and a navigation listener calls back more than once for one visit. */
    @Test
    fun theSameNameAgainIsNotAnotherVisit() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        CatchDev.setScreen("Home")
        CatchDev.setScreen("Cart")
        CatchDev.setScreen(" Cart ")
        CatchDev.setScreen("Home")

        assertReport("Home", "Home", "Cart", "Home")
    }

    @Test
    fun withoutANameAScreenGoesByItsActivitysTitleOrElseItsClass() {
        phone.startSdk()
        phone.open(MainActivity::class)
        phone.open(ProductActivity::class) { title = "Blue shoes" }

        assertReport("Blue shoes", "MainActivity", "Blue shoes")
    }

    @Test
    fun nullOrABlankNameGoesBackToTheActivitysOwn() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        for (none in listOf(null, "", " \n\t")) {
            CatchDev.setScreen("Cart")
            CatchDev.setScreen(none)
            assertEquals("after setScreen(\"$none\")", "MainActivity", phone.report().screen)
        }

        assertReport("MainActivity", "Cart", "MainActivity", "Cart", "MainActivity", "Cart", "MainActivity")
    }

    @Test
    fun aNameIsTrimmedAndCutAtTwoHundredCharacters() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen(" \n Cart  ") }
        assertReport("Cart", "Cart")

        val long = "x".repeat(200)
        CatchDev.setScreen(long + "yz")
        assertReport(long, "Cart", long)

        // Never through the middle of a character of two: half an emoji arrives as "?".
        val emojiOnTheLimit = "x".repeat(199)
        CatchDev.setScreen(emojiOnTheLimit + "🧾")
        assertReport(emojiOnTheLimit, "Cart", long, emojiOnTheLimit)
    }

    /** Titles can have personal data in them. Switched off, the trail has only what the app says. */
    @Test
    fun withAutomaticBreadcrumbsOffTheTrailHasOnlyTheScreensTheAppNames() {
        phone.startSdk()
        CatchDev.isAutomaticBreadcrumbsEnabled = false
        phone.open(MainActivity::class) { title = "Messages from Ana" }
        phone.open(ProductActivity::class) { CatchDev.setScreen("Product") }
        CatchDev.setScreen("Reviews")
        assertReport("Reviews", "Product", "Reviews")

        CatchDev.setScreen(null)
        assertReport("ProductActivity", "Product", "Reviews")
        phone.back()
        assertReport("Messages from Ana", "Product", "Reviews")
    }

    /** A sign-out: where the last user has been is gone, and the screen is still that screen. */
    @Test
    fun resetEmptiesTheTrailAndTheScreenKeepsItsName() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Orders") }
        CatchDev.setScreen("Account")

        CatchDev.reset()

        assertReport("Account")
        CatchDev.setScreen("Sign in")
        assertReport("Sign in", "Account", "Sign in") // the reporter above closed over Account
    }

    // MARK: - While an activity is being made

    /**
     * Navigation's listener calls back for the first time where it is added, in `onCreate`: no
     * activity shows yet. The screen was never called `MainActivity`, so the trail doesn't say so.
     */
    @Test
    fun aNameGivenInOnCreateIsTheFirstInTheTrail() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Home") }

        assertReport("Home", "Home")
    }

    /** The activity below was the last to show, and is paused by now. The name is not for it. */
    @Test
    fun aNameGivenInTheOnCreateOfASecondActivityIsNotTheFirstOnes() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        phone.open(ProductActivity::class) { CatchDev.setScreen("Product") }
        assertReport("Product", "Home", "Product")

        phone.back()
        assertReport("Home", "Home", "Product", "Home")
    }

    /** Android 10 and later say an activity is coming before its `onCreate` runs. */
    @Config(sdk = [33])
    @Test
    fun aNameGivenAboveSuperOnCreateIsThatActivitysToo() {
        phone.startSdk()
        phone.open(MainActivity::class, aboveSuper = { CatchDev.setScreen("Home") })
        phone.open(ProductActivity::class, aboveSuper = { CatchDev.setScreen("Product") })
        assertReport("Product", "Home", "Product")

        phone.back()
        assertReport("Home", "Home", "Product", "Home")
    }

    /** One place that names every activity, which the app may have hooked in before the SDK was. Android 10 and later. */
    @Config(sdk = [33])
    @Test
    fun anAppWideCallbackNamesTheActivityItIsCalledFor() {
        val names = mapOf<Class<*>, String>(MainActivity::class.java to "Home", ProductActivity::class.java to "Product")
        ApplicationProvider.getApplicationContext<Application>().registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
                    names[activity.javaClass]?.let { CatchDev.setScreen(it) } ?: Unit

                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            },
        )
        phone.startSdk()
        phone.open(MainActivity::class)
        phone.open(ProductActivity::class)

        assertReport("Product", "Home", "Product")
    }

    /** A splash screen that only sends the user on is never seen, and leaves its name to nobody. */
    @Test
    fun anActivityThatFinishesInOnCreateTakesItsNameWithIt() {
        phone.startSdk()
        phone.open(SplashActivity::class) {
            CatchDev.setScreen("Splash")
            finish()
        }
        phone.open(SplashActivity::class) {
            finish()
            CatchDev.setScreen("Splash")
        }
        phone.open(MainActivity::class)

        assertReport("MainActivity", "MainActivity")
    }

    // MARK: - Around start

    @Test
    fun aNameGivenBeforeStartAndWithNoActivityIsTheFirstActivitys() {
        CatchDev.setScreen("Home")
        phone.startSdk()
        phone.open(MainActivity::class)
        phone.open(ProductActivity::class)

        assertReport("ProductActivity", "Home", "ProductActivity")
    }

    @Test
    fun aNameTakenBackBeforeThereIsAnActivityIsNobodys() {
        phone.startSdk()
        CatchDev.setScreen("Home")
        CatchDev.setScreen(null)
        phone.open(MainActivity::class)

        assertReport("MainActivity", "MainActivity")
    }

    /** The SDK starts too late to hear that the activity was created. */
    @Test
    fun startInTheActivitysOnCreateAndThenTheName() {
        phone.open(MainActivity::class) {
            phone.startSdk(this)
            CatchDev.setScreen("Home")
        }
        phone.open(ProductActivity::class)

        assertReport("ProductActivity", "Home", "ProductActivity")
    }

    @Test
    fun theNameInTheActivitysOnCreateAndThenStart() {
        phone.open(MainActivity::class) {
            CatchDev.setScreen("Home")
            phone.startSdk(this)
        }
        phone.open(ProductActivity::class)

        assertReport("ProductActivity", "Home", "ProductActivity")
    }

    @Test
    fun startAboveSuperOnCreateAndThenTheName() {
        phone.open(MainActivity::class, aboveSuper = { phone.startSdk(this) }) { CatchDev.setScreen("Home") }
        phone.open(ProductActivity::class)

        assertReport("ProductActivity", "Home", "ProductActivity")
    }

    /** An activity from before the SDK's time is heard of for the first time as it stops, behind the new one. */
    @Test
    fun startInTheOnCreateOfASecondActivity() {
        phone.open(MainActivity::class)
        phone.open(ProductActivity::class) {
            phone.startSdk(this)
            CatchDev.setScreen("Product")
        }
        CatchDev.setScreen("Reviews")
        assertReport("Reviews", "Product", "Reviews")

        phone.back()
        assertReport("MainActivity", "Product", "Reviews", "MainActivity")
    }

    /** An app that asks first, say, and starts the SDK from a screen that already shows. */
    @Test
    fun aNameGivenAfterALateStartStaysWithTheScreenThatWasShowing() {
        phone.open(MainActivity::class)
        phone.startSdk()
        CatchDev.setScreen("Welcome")
        phone.open(ProductActivity::class)
        assertReport("ProductActivity", "ProductActivity")

        phone.back()
        assertReport("Welcome", "ProductActivity", "Welcome")
    }

    @Test
    fun aSplashScreenThatStartsTheSdkItselfLeavesItsNameToNobodyEither() {
        phone.open(SplashActivity::class) {
            phone.startSdk(this)
            CatchDev.setScreen("Splash")
            finish()
        }
        phone.open(MainActivity::class)

        assertReport("MainActivity", "MainActivity")
    }

    // MARK: - Leaving and coming back

    /** `onActivityResumed` comes again each time. The name is still the app's, and it is one visit. */
    @Test
    fun backFromTheBackgroundOrTheReporterIsNotAnotherVisit() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.goHomeAndComeBack()
        assertReport("Cart", "Cart")
        assertReport("Cart", "Cart") // after the reporter of the report before it
    }

    @Test
    fun norIsItForAScreenWithoutAName() {
        phone.startSdk()
        phone.open(MainActivity::class)
        phone.goHomeAndComeBack()
        assertReport("MainActivity", "MainActivity")
        assertReport("MainActivity", "MainActivity")
    }

    @Test
    fun backFromAnotherActivityTheScreenHasItsNameAndIsVisitedAgain() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.open(ProductActivity::class)
        phone.back()

        assertReport("Cart", "Cart", "ProductActivity", "Cart")
    }

    /** The app moves on underneath. This report is from where the reporter was opened; the next one isn't. */
    @Test
    fun aNameGivenWhileTheReporterIsOpenIsForTheScreenBelowIt() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }

        val report = phone.report(whileOpen = { CatchDev.setScreen("Receipt") })
        assertEquals(Phone.Report("Cart", listOf("Cart")), report)

        assertReport("Receipt", "Cart", "Receipt")
    }

    /** Where the user draws on the screenshot: an activity too, and the reporter's own. */
    @Test
    fun theScreenToDrawOnIsNotOneOfTheApps() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }

        val report = phone.report(whileOpen = {
            AnnotateBridge.input = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
            val drawing = Robolectric.buildActivity(AnnotateActivity::class.java).setup()
            CatchDev.setScreen("Receipt") // the app moves on underneath
            drawing.pause().stop().destroy()
        })
        assertEquals(Phone.Report("Cart", listOf("Cart")), report)

        assertReport("Receipt", "Cart", "Receipt")
    }

    @Test
    fun aNameGivenInTheBackgroundIsThereWhenTheUserComesBack() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.goHomeAndComeBack(meanwhile = { CatchDev.setScreen("Receipt") })

        assertReport("Receipt", "Cart", "Receipt")
    }

    /** Android hands over a result before it resumes the activity, and the app may navigate on it. */
    @Test
    fun aResultNamesTheScreenItComesBackTo() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.open(PaymentActivity::class)
        phone.back(beforeResume = { CatchDev.setScreen("Receipt") })

        assertReport("Receipt", "Cart", "PaymentActivity", "Receipt")
    }

    /** The same from one that let the cart show through: Android hadn't stopped it, so doesn't start it. */
    @Test
    fun aResultFromATranslucentActivityNamesTheScreenBelowToo() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.open(PaymentActivity::class, translucent = true)
        phone.back(beforeResume = { CatchDev.setScreen("Receipt") })

        assertReport("Receipt", "Cart", "PaymentActivity", "Receipt")
    }

    /** A payment library that calls the app back while its own activity is still closing. */
    @Test
    fun aNameGivenWhileTheActivityAboveIsFinishingIsForTheOneBelow() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.open(PaymentActivity::class, translucent = true)
        phone.back(beforePause = { CatchDev.setScreen("Receipt") })

        assertReport("Receipt", "Cart", "PaymentActivity", "Receipt")
    }

    /**
     * `FLAG_ACTIVITY_REORDER_TO_FRONT`, say: neither activity closes, and `onNewIntent` comes before
     * the resume. (Before Android 9 it comes before the start too, and nothing tells the two apart.)
     */
    @Test
    fun aNameGivenInOnNewIntentIsTheActivitysThatComesBackToTheFront() {
        phone.startSdk()
        val main = phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        val product = phone.open(ProductActivity::class) { CatchDev.setScreen("Product") }
        phone.switchTo(main, beforeResume = { CatchDev.setScreen("Offers") })
        assertReport("Offers", "Home", "Product", "Offers")

        phone.switchTo(product)
        assertReport("Product", "Home", "Product", "Offers", "Product")
    }

    /** From under a translucent one, which never stopped it: it is only resumed. */
    @Test
    fun aScreenThatComesBackToTheFrontWithoutAStartIsTheOneInFront() {
        phone.startSdk()
        val main = phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        phone.open(ProductActivity::class, translucent = true) { CatchDev.setScreen("Product") }
        phone.switchTo(main)
        CatchDev.setScreen("Offers")

        assertReport("Offers", "Home", "Product", "Home", "Offers")
    }

    /** It shows again, behind a translucent one, because the one that covered it has closed. */
    @Test
    fun aScreenThatStartsBehindAnotherIsNotTheOneInFront() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.open(PaymentActivity::class) { CatchDev.setScreen("Payment") }
        phone.open(ThanksActivity::class, translucent = true, inPlace = true)
        CatchDev.setScreen("Thank you")
        assertReport("Thank you", "Cart", "Payment", "ThanksActivity", "Thank you")

        phone.back()
        assertReport("Cart", "Cart", "Payment", "ThanksActivity", "Thank you", "Cart")
    }

    // MARK: - Two of one class, one again, and none

    @Test
    fun twoActivitiesOfOneClassEachHaveTheirOwnName() {
        phone.startSdk()
        phone.open(ProductActivity::class) { CatchDev.setScreen("Shoes") }
        phone.open(ProductActivity::class) { CatchDev.setScreen("Socks") }
        assertReport("Socks", "Shoes", "Socks")

        phone.back()
        assertReport("Shoes", "Shoes", "Socks", "Shoes")
    }

    /** The user did go from one to the other, whatever the two are called. */
    @Test
    fun twoActivitiesOfOneClassAreTwoVisits() {
        phone.startSdk()
        phone.open(ProductActivity::class)
        phone.open(ProductActivity::class)
        assertReport("ProductActivity", "ProductActivity", "ProductActivity")

        CatchDev.setScreen("Product")
        phone.open(ProductActivity::class) { CatchDev.setScreen("Product") }
        assertReport("Product", "ProductActivity", "ProductActivity", "Product", "Product")
    }

    /** A rotation: another instance of the activity, and the same screen. */
    @Test
    fun aRotationKeepsTheNameUntilTheAppGivesAnother() {
        phone.startSdk()
        val before = phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        val after = phone.rotate()
        assertNotSame(before, after)
        assertReport("Cart", "Cart")

        phone.rotate { CatchDev.setScreen("Cart") } // Navigation says again where it is
        assertReport("Cart", "Cart")

        phone.rotate { CatchDev.setScreen("Receipt") }
        assertReport("Receipt", "Cart", "Receipt")
    }

    @Test
    fun aRotationIsNotAnotherVisitToAScreenWithoutAName() {
        phone.startSdk()
        phone.open(MainActivity::class)
        phone.rotate()

        assertReport("MainActivity", "MainActivity")
    }

    /** The one below shows through, so it is replaced too, last, and goes through a resume. It isn't in front. */
    @Test
    fun aRotationWithATranslucentActivityInFrontLeavesItInFront() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.open(PaymentActivity::class, translucent = true) { CatchDev.setScreen("Pay by card") }
        phone.rotate()
        CatchDev.setScreen("Pay by bank")
        phone.back()

        assertEquals("Cart", phone.report().screen)
    }

    /** The state Android keeps for an activity outlives the process, and the name is in it. */
    @Test
    fun theNameIsThereWhenANewProcessMakesTheActivityAgain() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.loseTheProcessAndComeBack()

        assertReport("Cart", "Cart")
    }

    /** There is no activity then, and one that is made again after. The name is newer than the one in its state. */
    @Test
    fun aNameGivenWhileAndroidHasClosedTheActivityIsThereWhenItIsMadeAgain() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        phone.loseTheActivityAndComeBack(meanwhile = { CatchDev.setScreen("Receipt") })

        assertReport("Receipt", "Cart", "Receipt")
    }

    /** A dialog or a bottom sheet is a window of the same activity. */
    @Test
    fun aDialogChangesNothing() {
        phone.startSdk()
        val main = phone.open(MainActivity::class) { CatchDev.setScreen("Cart") }
        val dialog = AlertDialog.Builder(main).setMessage("Empty the cart?").show()
        assertReport("Cart", "Cart")

        dialog.dismiss()
        assertReport("Cart", "Cart")
    }

    /** The reporter asks for the activity it opens over, which another may be about to cover. */
    @Test
    fun eachActivityKeepsTheNameItWasGiven() {
        val screens = Screens()
        val cart = Robolectric.buildActivity(MainActivity::class.java).get()
        val payment = Robolectric.buildActivity(PaymentActivity::class.java).get()
        for ((activity, name) in listOf(cart to "Cart", payment to "Payment")) {
            screens.onActivityCreated(activity, null)
            screens.setName(name)
        }

        assertEquals("Cart", screens.nameOf(cart))
        assertEquals("Payment", screens.nameOf(payment))
    }

    // MARK: - Any thread, and memory

    @Test
    fun itCanBeCalledFromAnyThreadAtAnyMoment() {
        phone.startSdk()
        phone.open(MainActivity::class)
        thread { CatchDev.setScreen("From a worker") }.join()
        assertReport("From a worker", "MainActivity", "From a worker")

        val failures = CopyOnWriteArrayList<Throwable>()
        val workers = List(4) { worker ->
            thread {
                runCatching {
                    repeat(2_000) { n -> CatchDev.setScreen(if (n % 5 == 0) null else "Screen $worker.$n") }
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
        assertEquals("The last one", phone.report().screen)
    }

    @Test
    fun nothingKeepsAClosedActivityAlive() {
        phone.startSdk()
        phone.open(MainActivity::class) { CatchDev.setScreen("Home") }
        val closed = WeakReference(phone.open(ProductActivity::class) { CatchDev.setScreen("Product") })
        phone.back()

        val deadline = System.currentTimeMillis() + 10_000
        while (closed.get() != null && System.currentTimeMillis() < deadline) {
            System.gc()
            Thread.sleep(50)
        }
        assertNull("something still holds the closed activity", closed.get())
    }

    // MARK: - Helpers

    /** Sends a report from the screen in front, and checks which screen it says that is, and which it says came before. */
    private fun assertReport(screen: String, vararg trail: String) =
        assertEquals(Phone.Report(screen, trail.toList()), phone.report())
}
