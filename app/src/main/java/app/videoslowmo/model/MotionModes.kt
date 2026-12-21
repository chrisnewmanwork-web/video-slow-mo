package app.videoslowmo.model

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** A dominant motion between two frames, in full-resolution pixels (prev -> next). */
data class Motion(val dx: Float, val dy: Float)

/**
 * Finds the few dominant motions in a coarse motion field.
 *
 * In footage panned with a subject there are typically two or three: the subject (which the camera is
 * locked to, so roughly no motion), the background, and nearer objects such as fence poles that slide
 * past at a different rate. Interpolating with a handful of whole-layer motions, instead of a different
 * vector for every pixel, cannot tear the picture the way a dense flow field can.
 *
 * The vectors are binned into a 2-D histogram, smoothed, and its peaks picked one at a time.
 */
object MotionModes {

    /**
     * @param flowX,flowY per-block motion vectors (pixels)
     * @param binPx histogram bin size in pixels
     * @param minSepPx modes closer than this to a stronger mode (or to zero motion) are dropped
     * @param maxModes how many modes to return at most
     * @param minShare a mode must cover at least this fraction of the blocks
     */
    fun dominant(
        flowX: FloatArray,
        flowY: FloatArray,
        binPx: Float,
        minSepPx: Float,
        maxModes: Int,
        minShare: Float = 0.03f,
    ): List<Motion> {
        val n = flowX.size
        if (n == 0 || flowY.size != n || maxModes <= 0) return emptyList()

        var lim = 0f
        for (i in 0 until n) lim = max(lim, max(abs(flowX[i]), abs(flowY[i])))
        lim += binPx
        val bins = (2 * lim / binPx).toInt() + 1

        fun binOf(v: Float) = ((v + lim) / (2 * lim) * bins).toInt().coerceIn(0, bins - 1)
        fun centre(b: Int) = -lim + (b + 0.5f) * (2 * lim / bins)

        val raw = FloatArray(bins * bins)
        for (i in 0 until n) raw[binOf(flowX[i]) * bins + binOf(flowY[i])] += 1f
        val hist = smooth(raw, bins)

        val out = ArrayList<Motion>()
        val found = ArrayList<Motion>()
        repeat(maxModes + 2) {
            if (out.size >= maxModes) return@repeat
            var best = 0f
            var bi = -1
            for (k in hist.indices) if (hist[k] > best) {
                best = hist[k]
                bi = k
            }
            if (bi < 0) return@repeat
            val cx = centre(bi / bins)
            val cy = centre(bi % bins)

            // Refine to the mean of the vectors around the peak.
            var sx = 0.0
            var sy = 0.0
            var count = 0
            for (i in 0 until n) {
                if (hypot(flowX[i] - cx, flowY[i] - cy) < binPx * 1.5f) {
                    sx += flowX[i]
                    sy += flowY[i]
                    count++
                }
            }
            if (count == 0) {
                hist[bi] = 0f
                return@repeat
            }
            val m = Motion((sx / count).toFloat(), (sy / count).toFloat())

            // Whatever its strength, suppress this neighbourhood so the next peak is a different motion.
            for (bx in 0 until bins) for (by in 0 until bins) {
                if (hypot(centre(bx) - m.dx, centre(by) - m.dy) < minSepPx) hist[bx * bins + by] = 0f
            }

            val nearZero = hypot(m.dx, m.dy) < minSepPx / 2
            val duplicate = found.any { hypot(it.dx - m.dx, it.dy - m.dy) < minSepPx / 2 }
            found.add(m)
            if (count.toFloat() / n >= minShare && !nearZero && !duplicate) out.add(m)
        }
        return out
    }

    /** Separable [1 2 1] / 4 smoothing, about a one-bin Gaussian. */
    private fun smooth(src: FloatArray, bins: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val dst = FloatArray(src.size)
        for (x in 0 until bins) for (y in 0 until bins) {
            val a = src[x * bins + maxOf(0, y - 1)]
            val b = src[x * bins + y]
            val c = src[x * bins + minOf(bins - 1, y + 1)]
            tmp[x * bins + y] = (a + 2 * b + c) / 4f
        }
        for (x in 0 until bins) for (y in 0 until bins) {
            val a = tmp[maxOf(0, x - 1) * bins + y]
            val b = tmp[x * bins + y]
            val c = tmp[minOf(bins - 1, x + 1) * bins + y]
            dst[x * bins + y] = (a + 2 * b + c) / 4f
        }
        return dst
    }
}
