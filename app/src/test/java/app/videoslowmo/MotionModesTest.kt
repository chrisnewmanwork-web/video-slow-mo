package app.videoslowmo

import app.videoslowmo.model.MotionModes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class MotionModesTest {
    private fun field(vararg groups: Triple<Int, Float, Float>, noise: Float = 1.5f): Pair<FloatArray, FloatArray> {
        val rnd = Random(7)
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        for ((count, dx, dy) in groups) repeat(count) {
            xs.add(dx + rnd.nextGaussian().toFloat() * noise)
            ys.add(dy + rnd.nextGaussian().toFloat() * noise)
        }
        return xs.toFloatArray() to ys.toFloatArray()
    }

    @Test
    fun findsBackgroundAndForegroundMotionsButNotZero() {
        // 55% background, 30% near fence, 15% the subject (locked to the camera, ~no motion).
        val (fx, fy) = field(Triple(550, -96f, 0f), Triple(300, -34f, -2f), Triple(150, 0f, 0f))
        val modes = MotionModes.dominant(fx, fy, binPx = 12f, minSepPx = 36f, maxModes = 2)
        assertEquals(2, modes.size)
        assertEquals(-96f, modes[0].dx, 4f)
        assertEquals(-34f, modes[1].dx, 4f)
    }

    @Test
    fun strongestModeComesFirst() {
        val (fx, fy) = field(Triple(200, -30f, 0f), Triple(800, -90f, 4f))
        val modes = MotionModes.dominant(fx, fy, binPx = 12f, minSepPx = 36f, maxModes = 2)
        assertEquals(-90f, modes[0].dx, 4f)
        assertEquals(4f, modes[0].dy, 3f)
    }

    @Test
    fun staticSceneHasNoExtraMotions() {
        val (fx, fy) = field(Triple(1000, 0f, 0f))
        assertTrue(MotionModes.dominant(fx, fy, binPx = 12f, minSepPx = 36f, maxModes = 2).isEmpty())
    }

    @Test
    fun tinyOutlierGroupsAreIgnored() {
        val (fx, fy) = field(Triple(985, -80f, 0f), Triple(15, 120f, 60f))
        val modes = MotionModes.dominant(fx, fy, binPx = 12f, minSepPx = 36f, maxModes = 2)
        assertEquals(1, modes.size)
        assertEquals(-80f, modes[0].dx, 4f)
    }

    @Test
    fun emptyInputIsHandled() {
        assertTrue(MotionModes.dominant(FloatArray(0), FloatArray(0), 12f, 36f, 2).isEmpty())
    }
}
