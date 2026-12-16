package dev.catchdev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The Shake to Report tile's motion, held to the design's tables: where the tile, its phone,
 * "Shake", the report sheet and the colour of "Report" are at each moment the design names. The
 * iOS SDK's `ShakeHintMotionTests` hold its copy to the same numbers.
 */
class ShakeHintMotionTest {
    private fun pose(t: Double) = ShakeHintMotion.pose(t, reducesMotion = false)

    @Test
    fun itRuns4Point7SecondsAsDesigned() {
        assertEquals(4.7, ShakeHintMotion.duration(ShakeHintMotion.DESIGNED_HOLD_S), 1e-9)
    }

    @Test
    fun theTileSlidesInOnASpringRestsAndSlidesOut() {
        assertEquals("fully off the screen", 136.0, pose(0.0).offset, 1e-9)
        assertEquals("reaches its place at about 0.44 s", 0.0, pose(0.44).offset, 1.5)
        assertEquals("and overshoots to -2.7 at 0.56 s", -2.7, pose(0.56).offset, 0.3)
        var t = 0.94
        while (t <= 4.2) { assertEquals("at rest at $t", 0.0, pose(t).offset, 1e-9); t += 0.1 }
        assertEquals("a step back", -4.0, pose(4.36).offset, 1e-6)
        assertEquals("and away", 136.0, pose(4.7).offset, 1e-6)
        var last = pose(0.0).offset
        for (frame in 1..282) {
            val now = pose(frame / 60.0).offset
            assertTrue("frame $frame", abs(now - last) < if (frame < 276) 12 else 30)
            last = now
        }
    }

    @Test
    fun thePhoneSwingsShakesAndSettlesOnTheDesignsAngles() {
        val table = listOf(
            0.0 to -4.0, 0.24 to 2.0, 0.40 to -8.0, 0.58 to -28.0, 0.73 to -1.0, 0.88 to -25.0, 1.03 to -3.0,
            1.18 to -21.0, 1.32 to -8.0, 1.46 to -13.0, 4.20 to -13.0, 4.36 to -7.0, 4.53 to -27.0, 4.70 to -24.0,
        )
        for ((t, angle) in table) assertEquals("at $t s", angle, pose(t).angle, 1e-6)
        assertEquals(-13.0, pose(3.0).angle, 1e-9)
        assertEquals(-1.0, pose(0.12).angle, 1e-6)
    }

    @Test
    fun shakeMovesWithThePhone() {
        val table = listOf(0.5 to 0.0, 0.58 to -0.9, 0.73 to 0.9, 0.88 to -0.9, 1.03 to 0.8, 1.18 to -0.5, 1.32 to 0.3, 1.46 to 0.0)
        for ((t, x) in table) assertEquals("at $t s", x, pose(t).wordOffset, 1e-9)
        assertEquals(0.0, pose(0.2).wordOffset, 0.0)
        assertEquals(0.0, pose(3.0).wordOffset, 0.0)
    }

    @Test
    fun theReportSheetComesUpOnThePhonesScreen() {
        assertEquals(22.0, pose(1.49).sheetOffset, 0.0)
        assertEquals(-1.4, pose(1.78).sheetOffset, 1e-6)
        assertEquals(0.0, pose(1.94).sheetOffset, 1e-9)
        assertEquals(0.0, pose(4.6).sheetOffset, 0.0)
    }

    @Test
    fun reportBrightensWithTheSheetAndDimsBeforeTheTileLeaves() {
        assertEquals(0.0, pose(1.4).reportBrightness, 0.0)
        assertEquals(1.0, pose(1.78).reportBrightness, 1e-6)
        assertEquals(1.0, pose(3.05).reportBrightness, 1e-6)
        assertEquals(0.0, pose(3.65).reportBrightness, 1e-6)
    }

    @Test
    fun withReducedMotionNothingMovesAndTheTileFades() {
        var t = 0.0
        while (t <= 4.7) {
            val still = ShakeHintMotion.pose(t, reducesMotion = true)
            assertEquals(0.0, still.offset, 0.0)
            assertEquals(-13.0, still.angle, 0.0)
            assertEquals(0.0, still.sheetOffset, 0.0)
            t += 0.05
        }
        assertEquals(0.0, ShakeHintMotion.pose(0.0, reducesMotion = true).opacity, 0.0)
        assertEquals(1.0, ShakeHintMotion.pose(0.4, reducesMotion = true).opacity, 1e-9)
        assertEquals(1.0, ShakeHintMotion.pose(4.2, reducesMotion = true).opacity, 1e-9)
        assertEquals(0.5, ShakeHintMotion.pose(4.45, reducesMotion = true).opacity, 1e-9)
        assertEquals(0.0, ShakeHintMotion.pose(4.7, reducesMotion = true).opacity, 1e-9)
    }

    @Test
    fun aShorterRestStillEndsAway() {
        val end = ShakeHintMotion.duration(0.2)
        assertEquals(136.0, ShakeHintMotion.pose(end, 0.2, reducesMotion = false).offset, 1e-6)
    }
}
