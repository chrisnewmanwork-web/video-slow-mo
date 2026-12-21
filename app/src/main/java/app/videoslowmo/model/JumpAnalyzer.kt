package app.videoslowmo.model

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One detection of the horse in a sampled frame. Vertical values are normalised to the frame
 * height, with y = 0 at the top of the frame.
 */
data class HorseSample(val t: Double, val centerY: Double, val height: Double)

/** A stretch of the video (source seconds) that is a good candidate for slow motion. */
data class SuggestedMoment(val start: Double, val end: Double, val strength: Double)

enum class Sensitivity(val label: String, val threshold: Double) {
    /** Also picks up smaller hops and big strides. */
    HIGH("High", 0.10),
    MEDIUM("Medium", 0.16),

    /** Only clear, big jumps. */
    LOW("Low", 0.24),
}

/**
 * Turns a track of the horse's position into suggested slow-motion moments.
 *
 * The footage is assumed to be filmed panning with the horse, so the horse stays roughly in the
 * same place in the frame and absolute position is useless. What does change is its vertical
 * position *relative to where it normally sits*: in the air over a fence the horse rises above its
 * usual spot in the frame. So:
 *
 *  1. put the track on a regular time grid (short detection gaps are bridged),
 *  2. subtract a rolling-median baseline of the vertical position (the horse's usual spot),
 *  3. express the rise in units of the horse's own height so distance from the camera doesn't matter,
 *  4. every stretch where that rise exceeds the sensitivity threshold for long enough is a jump,
 *     padded at both ends to include take-off and landing.
 */
object JumpAnalyzer {
    private const val MAX_BRIDGED_GAP_SEC = 0.7
    private const val BASELINE_HALF_WINDOW_SEC = 1.5
    private const val MIN_JUMP_SEC = 0.25
    private const val MAX_JUMP_SEC = 3.0
    private const val JOIN_GAP_SEC = 0.3
    private const val PAD_BEFORE_SEC = 0.35
    private const val PAD_AFTER_SEC = 0.45

    fun findJumps(
        samples: List<HorseSample>,
        durationSec: Double,
        sampleStepSec: Double,
        sensitivity: Sensitivity,
    ): List<SuggestedMoment> {
        if (samples.size < 5 || durationSec <= 0.0) return emptyList()
        val step = sampleStepSec
        val n = floor(durationSec / step).toInt() + 1

        val cy = regularGrid(samples, n, step) { it.centerY }
        val hh = regularGrid(samples, n, step) { it.height }

        val validHeights = hh.filter { !it.isNaN() }
        if (validHeights.size < 5) return emptyList()
        val medianHeight = median(validHeights)
        if (medianHeight < 0.02) return emptyList()

        // Rise above the rolling-median baseline, in horse heights (positive = higher in frame).
        val half = max(1, (BASELINE_HALF_WINDOW_SEC / step).roundToInt())
        val rise = DoubleArray(n) { Double.NaN }
        for (i in 0 until n) {
            if (cy[i].isNaN()) continue
            val window = ArrayList<Double>(2 * half + 1)
            for (j in max(0, i - half)..min(n - 1, i + half)) if (!cy[j].isNaN()) window.add(cy[j])
            if (window.size < 5) continue
            rise[i] = (median(window) - cy[i]) / medianHeight
        }

        // 3-tap smoothing to suppress detection jitter.
        val smooth = DoubleArray(n) { Double.NaN }
        for (i in 0 until n) {
            if (rise[i].isNaN()) continue
            var sum = 0.0
            var count = 0
            for (j in max(0, i - 1)..min(n - 1, i + 1)) {
                if (!rise[j].isNaN()) {
                    sum += rise[j]
                    count++
                }
            }
            smooth[i] = sum / count
        }

        // Contiguous runs above the threshold.
        val threshold = sensitivity.threshold
        val runs = ArrayList<IntRange>()
        var i = 0
        while (i < n) {
            if (!smooth[i].isNaN() && smooth[i] > threshold) {
                var e = i
                while (e + 1 < n && !smooth[e + 1].isNaN() && smooth[e + 1] > threshold) e++
                runs.add(i..e)
                i = e + 1
            } else {
                i++
            }
        }

        // Join runs separated by a tiny dip, then keep those with a plausible jump length.
        val joinGap = ceil(JOIN_GAP_SEC / step).toInt()
        val joined = ArrayList<IntRange>()
        for (run in runs) {
            val last = joined.lastOrNull()
            if (last != null && run.first - last.last - 1 <= joinGap) {
                joined[joined.lastIndex] = last.first..run.last
            } else {
                joined.add(run)
            }
        }

        val moments = joined.mapNotNull { run ->
            val lengthSec = (run.last - run.first + 1) * step
            if (lengthSec < MIN_JUMP_SEC || lengthSec > MAX_JUMP_SEC) return@mapNotNull null
            var peak = 0.0
            for (k in run) peak = max(peak, smooth[k])
            SuggestedMoment(
                start = max(0.0, run.first * step - PAD_BEFORE_SEC),
                end = min(durationSec, (run.last + 1) * step + PAD_AFTER_SEC),
                strength = peak / threshold,
            )
        }

        // Padding can make neighbouring moments overlap: merge them.
        val merged = ArrayList<SuggestedMoment>()
        for (m in moments) {
            val last = merged.lastOrNull()
            if (last != null && m.start <= last.end) {
                merged[merged.lastIndex] = SuggestedMoment(last.start, max(last.end, m.end), max(last.strength, m.strength))
            } else {
                merged.add(m)
            }
        }
        return merged
    }

    /**
     * Builds speed-curve points that play at [baseSpeed] everywhere except the given moments, which
     * play at [slowSpeed], with [rampSec] eased transitions into and out of each one.
     */
    fun buildCurve(
        moments: List<SuggestedMoment>,
        durationSec: Double,
        slowSpeed: Double,
        rampSec: Double = 0.3,
        baseSpeed: Double = 1.0,
    ): List<SpeedPoint> {
        val raw = ArrayList<SpeedPoint>()
        raw.add(SpeedPoint(0.0, baseSpeed))

        // Group moments whose ramps would overlap so the curve stays in order.
        val groups = ArrayList<Pair<Double, Double>>()
        for (m in moments.sortedBy { it.start }) {
            val start = m.start.coerceIn(0.0, durationSec)
            val end = m.end.coerceIn(start, durationSec)
            val last = groups.lastOrNull()
            if (last != null && start - rampSec <= last.second + rampSec) {
                groups[groups.lastIndex] = last.first to max(last.second, end)
            } else {
                groups.add(start to end)
            }
        }
        for ((start, end) in groups) {
            raw.add(SpeedPoint(max(0.0, start - rampSec), baseSpeed))
            raw.add(SpeedPoint(start, slowSpeed))
            raw.add(SpeedPoint(end, slowSpeed))
            raw.add(SpeedPoint(min(durationSec, end + rampSec), baseSpeed))
        }
        raw.add(SpeedPoint(durationSec, baseSpeed))

        // Points closer than 20 ms collapse into one (the later speed wins, the earlier time stays).
        val out = ArrayList<SpeedPoint>()
        for (p in raw) {
            val last = out.lastOrNull()
            if (last != null && p.t - last.t < 0.02) {
                out[out.lastIndex] = SpeedPoint(last.t, p.speed)
            } else {
                out.add(p)
            }
        }
        out[0] = SpeedPoint(0.0, out[0].speed)
        out[out.lastIndex] = SpeedPoint(durationSec, out[out.lastIndex].speed)
        return out
    }

    /** Resamples detections onto a regular grid, linearly bridging short gaps. NaN = no data. */
    private fun regularGrid(
        samples: List<HorseSample>,
        n: Int,
        step: Double,
        value: (HorseSample) -> Double,
    ): DoubleArray {
        val sorted = samples.sortedBy { it.t }
        val out = DoubleArray(n) { Double.NaN }
        var j = 0
        for (i in 0 until n) {
            val t = i * step
            while (j < sorted.size && sorted[j].t < t - 1e-9) j++
            val next = sorted.getOrNull(j)
            val prev = sorted.getOrNull(j - 1)
            if (next != null && abs(next.t - t) < 1e-6) {
                out[i] = value(next)
            } else if (prev != null && next != null && next.t - prev.t <= MAX_BRIDGED_GAP_SEC) {
                val f = (t - prev.t) / (next.t - prev.t)
                out[i] = value(prev) + (value(next) - value(prev)) * f
            }
        }
        return out
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }
}
