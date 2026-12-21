package app.videoslowmo

import app.videoslowmo.model.SpeedCurve
import app.videoslowmo.model.SpeedPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedCurveTest {

    @Test
    fun constantDoubleSpeedHalvesTheDuration() {
        val curve = SpeedCurve.constant(10.0, 2.0)
        assertEquals(5.0, curve.outputDurationSec, 1e-6)
        assertEquals(5.0, curve.sourceTimeAt(2.5), 1e-6)
        assertEquals(2.5, curve.outputTimeAt(5.0), 1e-6)
    }

    @Test
    fun constantQuarterSpeedQuadruplesTheDuration() {
        val curve = SpeedCurve.constant(4.0, 0.25)
        assertEquals(16.0, curve.outputDurationSec, 1e-6)
        assertEquals(1.0, curve.sourceTimeAt(4.0), 1e-6)
    }

    @Test
    fun speedInterpolatesInLogSpace() {
        val points = listOf(SpeedPoint(0.0, 0.5), SpeedPoint(10.0, 2.0))
        assertEquals(1.0, SpeedCurve(points, 10.0, smooth = false).speedAt(5.0), 1e-9)
        assertEquals(1.0, SpeedCurve(points, 10.0, smooth = true).speedAt(5.0), 1e-9)
        assertEquals(0.5, SpeedCurve(points, 10.0).speedAt(0.0), 1e-9)
        assertEquals(2.0, SpeedCurve(points, 10.0).speedAt(10.0), 1e-9)
    }

    @Test
    fun speedIsClampedToTheSupportedRange() {
        val curve = SpeedCurve(listOf(SpeedPoint(0.0, 100.0), SpeedPoint(10.0, 0.001)), 10.0)
        assertEquals(SpeedCurve.MAX_SPEED, curve.speedAt(0.0), 1e-9)
        assertEquals(SpeedCurve.MIN_SPEED, curve.speedAt(10.0), 1e-9)
    }

    @Test
    fun sourceAndOutputTimeAreInverseAndMonotonic() {
        val curve = SpeedCurve(
            listOf(SpeedPoint(0.0, 1.0), SpeedPoint(5.0, 0.2), SpeedPoint(10.0, 4.0)),
            10.0,
        )
        var previous = -1.0
        var s = 0.0
        while (s <= 10.0) {
            val out = curve.outputTimeAt(s)
            assertTrue("output time must increase", out > previous)
            assertEquals(s, curve.sourceTimeAt(out), 1e-6)
            previous = out
            s += 0.37
        }
        assertEquals(10.0, curve.sourceTimeAt(curve.outputDurationSec), 1e-9)
        assertEquals(0.0, curve.sourceTimeAt(0.0), 1e-9)
    }

    @Test
    fun slowSectionTakesLongerThanFastSection() {
        val curve = SpeedCurve(
            listOf(
                SpeedPoint(0.0, 0.25), SpeedPoint(4.9, 0.25),
                SpeedPoint(5.1, 4.0), SpeedPoint(10.0, 4.0),
            ),
            10.0,
        )
        val slowHalf = curve.outputTimeAt(5.0)
        val fastHalf = curve.outputDurationSec - slowHalf
        assertTrue(slowHalf > 10 * fastHalf)
    }
}
