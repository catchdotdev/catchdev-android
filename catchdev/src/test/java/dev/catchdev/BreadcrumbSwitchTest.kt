package dev.catchdev

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [CatchDev.isAutomaticBreadcrumbsEnabled], the same switch as iOS: off stops new screens
 * joining the trail, and on resumes it. What the app names itself joins either way: [SetScreenTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BreadcrumbSwitchTest {
    @get:Rule
    val phone = Phone()

    class HomeActivity : HostActivity()
    class CheckoutActivity : HostActivity()
    class ReceiptActivity : HostActivity()

    @Test
    fun offStopsNewScreensAndOnResumes() {
        phone.startSdk()
        phone.open(HomeActivity::class)
        assertEquals(listOf("HomeActivity"), phone.report().trail)

        CatchDev.isAutomaticBreadcrumbsEnabled = false
        phone.open(CheckoutActivity::class)
        assertEquals(listOf("HomeActivity"), phone.report().trail)

        CatchDev.isAutomaticBreadcrumbsEnabled = true
        phone.open(ReceiptActivity::class)
        assertEquals(listOf("HomeActivity", "ReceiptActivity"), phone.report().trail)
    }
}
