package app.videoslowmo

import app.videoslowmo.model.HorseSample
import app.videoslowmo.model.SavedProject
import app.videoslowmo.model.SpeedPoint
import app.videoslowmo.model.SuggestedMoment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SavedProjectTest {
    private val project = SavedProject(
        savedAt = 1_766_400_000_000L,
        points = listOf(SpeedPoint(0.0, 1.0), SpeedPoint(4.5, 0.5), SpeedPoint(10.0, 1.0)),
        smooth = true,
        interpolation = "BLEND",
        reduceGhosting = true,
        outputFps = 30,
        suggestedSpeed = 0.5,
        sensitivity = "MEDIUM",
        moments = listOf(SuggestedMoment(4.0, 5.0, 0.3)),
        disabledMoments = setOf(0),
        horseSamples = listOf(HorseSample(0.125, 0.5, 0.25), HorseSample(0.25, 0.48, 0.25)),
        framesAnalysed = 80,
    )

    @Test
    fun roundTripsThroughJson() {
        assertEquals(project, SavedProject.fromJson(project.toJson()))
    }

    @Test
    fun roundTripsAnEmptyAnalysis() {
        val p = project.copy(moments = emptyList(), disabledMoments = emptySet(), horseSamples = emptyList(), framesAnalysed = -1)
        assertEquals(p, SavedProject.fromJson(p.toJson()))
    }

    @Test
    fun rejectsDamagedText() {
        assertNull(SavedProject.fromJson("not json"))
        assertNull(SavedProject.fromJson("{\"savedAt\":1}"))
    }
}
