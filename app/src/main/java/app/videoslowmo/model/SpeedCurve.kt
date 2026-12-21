package app.videoslowmo.model

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** A control point of the speed curve: at [t] seconds into the SOURCE video, play at [speed]x. */
data class SpeedPoint(val t: Double, val speed: Double)

/**
 * A playback-speed curve over the source video.
 *
 * Speed is interpolated between control points in log space (so 0.5x -> 2x passes through 1x at
 * the midpoint rather than 1.25x), optionally eased with a smoothstep so the curve is flat at each
 * control point. The curve also provides the time mapping between source time and output time,
 * which is what the exporter uses to decide which source moment each output frame shows:
 *
 *   outputTime(s) = integral from 0 to s of 1 / speed(u) du
 */
class SpeedCurve(
    points: List<SpeedPoint>,
    val durationSec: Double,
    val smooth: Boolean = true,
) {
    companion object {
        const val MIN_SPEED = 0.1
        const val MAX_SPEED = 8.0

        fun constant(durationSec: Double, speed: Double = 1.0) = SpeedCurve(
            listOf(SpeedPoint(0.0, speed), SpeedPoint(durationSec, speed)),
            durationSec,
        )
    }

    private val pts: List<SpeedPoint> =
        points.sortedBy { it.t }.map { it.copy(speed = it.speed.coerceIn(MIN_SPEED, MAX_SPEED)) }

    private val step: Double
    private val outTimes: DoubleArray

    /** Length of the exported video in seconds. */
    val outputDurationSec: Double

    init {
        require(durationSec > 0.0) { "duration must be positive" }
        require(pts.isNotEmpty()) { "at least one control point is required" }

        step = max(0.005, durationSec / 20000.0)
        val n = ceil(durationSec / step).toInt()
        outTimes = DoubleArray(n + 1)
        var prevInv = 1.0 / speedAt(0.0)
        for (i in 1..n) {
            val s0 = min((i - 1) * step, durationSec)
            val s1 = min(i * step, durationSec)
            val inv = 1.0 / speedAt(s1)
            outTimes[i] = outTimes[i - 1] + (s1 - s0) * 0.5 * (prevInv + inv)
            prevInv = inv
        }
        outputDurationSec = outTimes[n]
    }

    /** Playback speed (x) at the given source time. */
    fun speedAt(t: Double): Double {
        val first = pts.first()
        val last = pts.last()
        if (t <= first.t) return first.speed
        if (t >= last.t) return last.speed
        val hi = pts.indexOfFirst { it.t > t }
        val a = pts[hi - 1]
        val b = pts[hi]
        val span = b.t - a.t
        if (span <= 1e-9) return b.speed
        var u = (t - a.t) / span
        if (smooth) u = u * u * (3.0 - 2.0 * u)
        return exp(ln(a.speed) + (ln(b.speed) - ln(a.speed)) * u)
    }

    /** Output (exported video) time at which the given source time is shown. */
    fun outputTimeAt(sourceSec: Double): Double {
        if (sourceSec <= 0.0) return 0.0
        if (sourceSec >= durationSec) return outputDurationSec
        val x = sourceSec / step
        val i = x.toInt().coerceIn(0, outTimes.size - 2)
        val f = (x - i).coerceIn(0.0, 1.0)
        return outTimes[i] + (outTimes[i + 1] - outTimes[i]) * f
    }

    /** Source time that is shown at the given output time. Inverse of [outputTimeAt]. */
    fun sourceTimeAt(outputSec: Double): Double {
        if (outputSec <= 0.0) return 0.0
        if (outputSec >= outputDurationSec) return durationSec
        var lo = 0
        var hi = outTimes.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (outTimes[mid] <= outputSec) lo = mid else hi = mid
        }
        val o0 = outTimes[lo]
        val o1 = outTimes[hi]
        val s0 = min(lo * step, durationSec)
        val s1 = min(hi * step, durationSec)
        val f = if (o1 > o0) (outputSec - o0) / (o1 - o0) else 0.0
        return s0 + (s1 - s0) * f
    }
}
