package app.videoslowmo

import app.videoslowmo.model.HorseSample
import app.videoslowmo.model.JumpAnalyzer
import app.videoslowmo.model.Sensitivity
import app.videoslowmo.model.SuggestedMoment
import app.videoslowmo.model.SpeedPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class JumpAnalyzerTest {
    private val step = 0.125

    /** A horse cantering at y = 0.6 with a small stride bob, rising [lift] over each [jumpTimes]..+1s. */
    private fun track(duration: Double, jumpTimes: List<Double>, lift: Double, height: Double = 0.4): List<HorseSample> {
        val out = ArrayList<HorseSample>()
        var t = 0.0
        while (t <= duration + 1e-9) {
            var y = 0.6 + 0.01 * sin(2 * PI * t / 0.5)
            for (j in jumpTimes) if (t > j && t < j + 1.0) y -= lift * sin(PI * (t - j))
            out.add(HorseSample(t, y, height))
            t += step
        }
        return out
    }

    @Test
    fun findsASingleJump() {
        val moments = JumpAnalyzer.findJumps(track(12.0, listOf(5.0), 0.25), 12.0, step, Sensitivity.MEDIUM)
        assertEquals(1, moments.size)
        assertTrue("starts around take-off: ${moments[0].start}", moments[0].start in 4.3..5.2)
        assertTrue("ends after landing: ${moments[0].end}", moments[0].end in 5.9..6.9)
    }

    @Test
    fun findsEachJumpOfACourse() {
        val moments = JumpAnalyzer.findJumps(track(30.0, listOf(5.0, 12.0, 20.0), 0.25), 30.0, step, Sensitivity.MEDIUM)
        assertEquals(3, moments.size)
        assertTrue(moments[0].end < moments[1].start)
        assertTrue(moments[1].end < moments[2].start)
    }

    @Test
    fun flatRideHasNoJumps() {
        val moments = JumpAnalyzer.findJumps(track(20.0, emptyList(), 0.0), 20.0, step, Sensitivity.MEDIUM)
        assertTrue(moments.isEmpty())
    }

    @Test
    fun lowSensitivityIgnoresSmallHops() {
        val small = track(12.0, listOf(5.0), 0.08) // rise of 0.2 horse-heights
        assertTrue(JumpAnalyzer.findJumps(small, 12.0, step, Sensitivity.LOW).isEmpty())
        assertEquals(1, JumpAnalyzer.findJumps(small, 12.0, step, Sensitivity.HIGH).size)
    }

    @Test
    fun jumpSizeIsRelativeToTheHorseHeight() {
        // The same absolute rise reads as a bigger jump when the horse is smaller in the frame.
        val far = track(12.0, listOf(5.0), 0.1, height = 0.15)
        assertEquals(1, JumpAnalyzer.findJumps(far, 12.0, step, Sensitivity.MEDIUM).size)
    }

    @Test
    fun tooFewDetectionsGivesNothing() {
        val few = listOf(HorseSample(0.0, 0.5, 0.4), HorseSample(1.0, 0.5, 0.4))
        assertTrue(JumpAnalyzer.findJumps(few, 5.0, step, Sensitivity.HIGH).isEmpty())
    }

    @Test
    fun curveSlowsOnlyTheMoments() {
        val points = JumpAnalyzer.buildCurve(listOf(SuggestedMoment(5.0, 6.0, 1.0)), 20.0, 0.25, rampSec = 0.3)
        assertEquals(
            listOf(
                SpeedPoint(0.0, 1.0), SpeedPoint(4.7, 1.0), SpeedPoint(5.0, 0.25),
                SpeedPoint(6.0, 0.25), SpeedPoint(6.3, 1.0), SpeedPoint(20.0, 1.0),
            ),
            points.map { SpeedPoint(Math.round(it.t * 1000) / 1000.0, it.speed) },
        )
    }

    @Test
    fun curveHandlesMomentsAtTheEdgesAndCloseTogether() {
        val atStart = JumpAnalyzer.buildCurve(listOf(SuggestedMoment(0.0, 1.0, 1.0)), 20.0, 0.25)
        assertEquals(0.0, atStart.first().t, 0.0)
        assertEquals(0.25, atStart.first().speed, 1e-9)

        val close = JumpAnalyzer.buildCurve(
            listOf(SuggestedMoment(5.0, 6.0, 1.0), SuggestedMoment(6.4, 7.4, 1.0)), 20.0, 0.25,
        )
        assertTrue("times must strictly increase", close.zipWithNext().all { (a, b) -> b.t > a.t })
        assertEquals(20.0, close.last().t, 0.0)
        // Close moments share one slow section.
        assertEquals(1, close.count { it.t in 4.0..8.0 && it.speed < 1.0 && it.t < 6.1 })
    }
}
