package dev.catchdev

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The Shake to Report tile's motion: where each of its parts is at a moment, from the moment it
 * starts to appear. The tile slides in from past the end edge, its phone swings with the slide and
 * shakes, a report sheet comes up on the phone's screen, and the tile slides out again.
 *
 * One function of time, with no state: the view draws whatever [pose] says, frame by frame, and
 * tests ask it about any moment. The numbers are the design's, in dp and degrees, and the iOS
 * SDK's `ShakeHintMotion` has the same. `holdS` is how long the tile rests between coming in and
 * going out (3.26 s as designed, so that the whole runs 4.7 s).
 */
internal object ShakeHintMotion {
    /** Where the parts of the tile are. */
    data class Pose(
        /** How far the tile is from its resting place towards the end edge, in dp. */
        val offset: Double,
        /** The phone's angle, in degrees; negative leans it back, towards the words' side. */
        val angle: Double,
        /** How far "Shake" is moved sideways, with the phone's shake. */
        val wordOffset: Double,
        /** How far the report sheet is below its place on the phone's screen; 22 is out of sight. */
        val sheetOffset: Double,
        /** How bright "Report" is, from 0 (dim) to 1. */
        val reportBrightness: Double,
        /** How opaque the whole tile is. */
        val opacity: Double,
    )

    /** The tile as it rests, as reduced motion shows it throughout. */
    val REST = Pose(offset = 0.0, angle = -13.0, wordOffset = 0.0, sheetOffset = 0.0, reportBrightness = 0.0, opacity = 1.0)

    /** How far past its resting place the tile starts and ends: fully off the screen. */
    const val AWAY = 136.0
    const val IN_S = 0.94
    const val DESIGNED_HOLD_S = 3.26
    const val OUT_S = 0.5

    fun duration(holdS: Double): Double = IN_S + max(0.0, holdS) + OUT_S

    fun pose(timeS: Double, holdS: Double = DESIGNED_HOLD_S, reducesMotion: Boolean): Pose {
        val hold = max(0.0, holdS)
        val leaving = IN_S + hold
        val t = min(max(timeS, 0.0), leaving + OUT_S)
        if (reducesMotion) {
            val opacity = when {
                t < 0.4 -> t / 0.4
                t > leaving -> 1 - (t - leaving) / OUT_S
                else -> 1.0
            }
            return REST.copy(opacity = opacity)
        }
        return Pose(
            offset = offset(t, leaving),
            angle = angle(t, leaving),
            wordOffset = if (t < leaving) interpolate(WORD, t) { it } else 0.0,
            sheetOffset = sheet(t),
            reportBrightness = brightness(t, leaving),
            opacity = 1.0,
        )
    }

    /** In: a spring (response 0.7 s, damping fraction 0.78) from [AWAY]. Out: a step back of 4, then away. */
    private fun offset(t: Double, leaving: Double): Double {
        if (t >= leaving) {
            val back = leaving + 0.16
            if (t < back) return -4 * bezier(0.3, 0.0, 0.5, 1.0, (t - leaving) / 0.16)
            return -4 + (AWAY + 4) * bezier(0.6, 0.02, 0.9, 0.5, (t - back) / (OUT_S - 0.16))
        }
        if (t >= IN_S) return 0.0
        val omega = 2 * PI / 0.7
        val damping = 0.78
        val damped = omega * sqrt(1 - damping * damping)
        val spring = AWAY * exp(-damping * omega * t) * (cos(damped * t) + damping * omega / damped * sin(damped * t))
        // What is left of the spring by 0.94 s (a tenth of a point) is let go over the last tenth
        // of a second, so that the tile comes to rest exactly where it rests.
        return if (t > IN_S - 0.1) spring * min(1.0, (IN_S - t) / 0.1) else spring
    }

    private val ANGLE_IN = listOf(
        0.0 to -4.0, 0.24 to 2.0, 0.40 to -8.0, 0.58 to -28.0, 0.73 to -1.0,
        0.88 to -25.0, 1.03 to -3.0, 1.18 to -21.0, 1.32 to -8.0, 1.46 to -13.0,
    )

    /** After the tile starts to leave, in seconds from then. */
    private val ANGLE_OUT = listOf(0.16 to -7.0, 0.33 to -27.0, 0.5 to -24.0)

    private fun angle(t: Double, leaving: Double): Double {
        if (t < leaving) return interpolate(ANGLE_IN, t, ::easeInOut)
        // From wherever the phone is when the tile starts to leave: as designed, at rest.
        val track = listOf(0.0 to interpolate(ANGLE_IN, leaving, ::easeInOut)) + ANGLE_OUT
        return interpolate(track, t - leaving, ::easeInOut)
    }

    private val WORD = listOf(
        0.50 to 0.0, 0.58 to -0.9, 0.73 to 0.9, 0.88 to -0.9, 1.03 to 0.8, 1.18 to -0.5, 1.32 to 0.3, 1.46 to 0.0,
    )

    private fun sheet(t: Double): Double = when {
        t < 1.5 -> 22.0
        t < 1.78 -> 22 + (-1.4 - 22) * bezier(0.2, 0.9, 0.3, 1.0, (t - 1.5) / 0.28)
        t < 1.94 -> -1.4 + 1.4 * easeInOut((t - 1.78) / 0.16)
        else -> 0.0
    }

    /** Dim until the sheet comes up, bright as it is up, dim again before the tile leaves. */
    private fun brightness(t: Double, leaving: Double): Double {
        val rise = if (t < 1.5) 0.0 else min(1.0, ease((t - 1.5) / 0.28))
        val fallFrom = leaving - 1.15
        val fall = if (t < fallFrom) 1.0 else max(0.0, 1 - ease((t - fallFrom) / 0.6))
        return min(rise, fall)
    }

    private fun interpolate(track: List<Pair<Double, Double>>, t: Double, curve: (Double) -> Double): Double {
        if (t <= track.first().first) return track.first().second
        if (t >= track.last().first) return track.last().second
        for (i in 0 until track.size - 1) {
            val (fromT, from) = track[i]
            val (toT, to) = track[i + 1]
            if (t < toT) return from + (to - from) * curve((t - fromT) / (toT - fromT))
        }
        return track.last().second
    }

    /** CSS's `ease-in-out`. */
    fun easeInOut(x: Double): Double = bezier(0.42, 0.0, 0.58, 1.0, x)

    /** CSS's `ease`. */
    fun ease(x: Double): Double = bezier(0.25, 0.1, 0.25, 1.0, x)

    /** A CSS `cubic-bezier(x1, y1, x2, y2)` at [x], from 0 to 1. */
    fun bezier(x1: Double, y1: Double, x2: Double, y2: Double, x: Double): Double {
        val target = min(max(x, 0.0), 1.0)
        fun curve(a: Double, b: Double, s: Double) = 3 * a * s * (1 - s) * (1 - s) + 3 * b * s * s * (1 - s) + s * s * s
        // x(s) rises from 0 to 1: halve the interval until it gives x.
        var low = 0.0
        var high = 1.0
        var s = target
        repeat(40) {
            s = (low + high) / 2
            if (curve(x1, x2, s) < target) low = s else high = s
        }
        return curve(y1, y2, s).let { if (abs(it) < 1e-12) 0.0 else it }
    }
}
