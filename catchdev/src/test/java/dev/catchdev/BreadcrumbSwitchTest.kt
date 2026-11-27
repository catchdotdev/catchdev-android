package dev.catchdev

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [CatchDev.isAutomaticBreadcrumbsEnabled], the same switch as iOS: off stops new screens
 * joining the trail, and on resumes it. The trail is process-wide, so each test starts empty.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BreadcrumbSwitchTest {
    @Before
    fun setUp() {
        CatchDev.isAutomaticBreadcrumbsEnabled = true
        CatchDev.clearBreadcrumbsForTesting()
    }

    @After
    fun tearDown() {
        CatchDev.isAutomaticBreadcrumbsEnabled = true
        CatchDev.clearBreadcrumbsForTesting()
    }

    @Test
    fun offStopsNewScreensAndOnResumes() {
        CatchDev.recordBreadcrumb("Home")
        assertEquals(1, CatchDev.breadcrumbCount())

        CatchDev.isAutomaticBreadcrumbsEnabled = false
        CatchDev.recordBreadcrumb("Checkout")
        assertEquals(1, CatchDev.breadcrumbCount())

        CatchDev.isAutomaticBreadcrumbsEnabled = true
        CatchDev.recordBreadcrumb("Receipt")
        assertEquals(2, CatchDev.breadcrumbCount())
    }
}
