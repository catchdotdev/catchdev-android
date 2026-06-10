package dev.catch.catchdev

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeviceContextTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun platformIsAndroid() {
        assertEquals("android", DeviceContext.PLATFORM)
    }

    @Test
    fun osVersionNotEmpty() {
        assertTrue(DeviceContext.osVersion.isNotEmpty())
    }

    @Test
    fun deviceNotEmpty() {
        assertTrue(DeviceContext.device.isNotEmpty())
    }

    @Test
    fun appContextResolvesWithoutThrowing() {
        DeviceContext.appVersion(context)
        DeviceContext.appBuild(context)
    }
}
