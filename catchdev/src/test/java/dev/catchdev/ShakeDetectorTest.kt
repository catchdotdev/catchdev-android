package dev.catchdev

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import kotlin.math.sqrt

/**
 * What counts as a shake. An emulator has no way to be shaken from a test, so the detector is
 * fed the accelerometer readings a shake would produce: a phone at rest reads 1 g, and the
 * reporter opens above 2.7 g, at most once a second.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShakeDetectorTest {
    /** When each shake was reported, in the clock the detector itself uses. */
    private val shakes = mutableListOf<Long>()
    private val detector = ShakeDetector { shakes += System.currentTimeMillis() }

    @Test
    fun aPhoneLyingStillOrMovedGentlyIsNotAShake() {
        detector.onSensorChanged(reading(0f, 0f, SensorManager.GRAVITY_EARTH)) // flat on a table
        detector.onSensorChanged(force(1.5f)) // picked up
        detector.onSensorChanged(force(2.6f)) // just under the threshold

        assertEquals(0, shakes.size)
    }

    @Test
    fun aHardShakeIsReportedWhicheverWayThePhoneMoves() {
        detector.onSensorChanged(force(2.8f))
        assertEquals(1, shakes.size)

        // The force counts, not the axis it is on or its sign.
        for (reading in listOf(reading(-3f * G, 0f, 0f), reading(0f, 3f * G, 0f), reading(0f, 0f, -3f * G))) {
            val sideways = ShakeDetector { shakes += System.currentTimeMillis() }
            sideways.onSensorChanged(reading)
        }
        assertEquals(4, shakes.size)
    }

    /** One shake is many readings over the threshold. They open one reporter, not one each. */
    @Test
    fun theReadingsOfOneShakeAreReportedOnce() {
        val started = System.currentTimeMillis()
        repeat(20) { detector.onSensorChanged(force(3f)) }
        assumeTrue("the machine stalled for the whole of the pause between two shakes", System.currentTimeMillis() - started < 900)

        assertEquals(1, shakes.size)
    }

    @Test
    fun aSecondShakeIsReportedOnceASecondHasPassed() {
        val deadline = System.currentTimeMillis() + 10_000
        while (shakes.size < 2 && System.currentTimeMillis() < deadline) {
            detector.onSensorChanged(force(3f))
            Thread.sleep(20)
        }

        assertEquals(2, shakes.size)
        assertTrue("the second came ${shakes[1] - shakes[0]} ms after the first", shakes[1] - shakes[0] >= 1_000)
    }

    @Test
    fun nothingIsReportedWhileShakeToReportIsOff() {
        detector.isEnabled = false
        detector.onSensorChanged(force(3f))
        assertEquals(0, shakes.size)

        detector.isEnabled = true
        detector.onSensorChanged(force(3f))
        assertEquals(1, shakes.size)
    }

    /** A sensor manager delivers whatever a listener is registered for. Only acceleration is a shake. */
    @Test
    fun aReadingFromAnotherSensorIsIgnored() {
        detector.onSensorChanged(reading(40f, 40f, 40f, sensor = Sensor.TYPE_GYROSCOPE))
        detector.onSensorChanged(reading(40f, 40f, 40f, sensor = Sensor.TYPE_MAGNETIC_FIELD))

        assertEquals(0, shakes.size)
    }

    // MARK: - Helpers

    /** A reading of [g] times gravity, spread over the three axes. */
    private fun force(g: Float): SensorEvent {
        val each = g * G / sqrt(3f)
        return reading(each, each, each)
    }

    private fun reading(x: Float, y: Float, z: Float, sensor: Int = Sensor.TYPE_ACCELEROMETER): SensorEvent =
        SensorEventBuilder.newBuilder().setSensor(ShadowSensor.newInstance(sensor)).setValues(floatArrayOf(x, y, z)).build()

    private companion object {
        const val G = SensorManager.GRAVITY_EARTH
    }
}
