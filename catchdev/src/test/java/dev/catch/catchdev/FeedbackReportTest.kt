package dev.catch.catchdev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedbackReportTest {
    @Test
    fun defaults() {
        val report = FeedbackReport("hi")
        assertEquals("catchdev-android", report.sdk)
        assertEquals(SdkInfo.VERSION, report.sdkVersion)
        assertTrue(report.time.isNotEmpty())
    }

    @Test
    fun metadataJsonNullWhenEmpty() {
        assertNull(FeedbackReport("hi").metadataJson())
    }

    @Test
    fun metadataJsonSortedAndStable() {
        val report = FeedbackReport("hi").apply { metadata = mapOf("b" to "2", "a" to "1") }
        assertEquals("{\"a\":\"1\",\"b\":\"2\"}", report.metadataJson())
    }
}
