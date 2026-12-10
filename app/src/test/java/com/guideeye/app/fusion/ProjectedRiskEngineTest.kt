package com.guideeye.app.fusion

import com.guideeye.app.vision.Detection
import com.guideeye.app.vision.TwoStageObjectTracker
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectedRiskEngineTest {
    private val person = TwoStageObjectTracker.TrackedDetection(1L, Detection(0, .9f, .35f, .2f, .65f, .8f))

    private fun evaluate(distance: Double, ttc: Double?): ProjectedRiskEngine.Level {
        val measurement = ProjectedObjectDistance.Measurement(1L, 0, 0, distance, 1000L, listOf(0, 1), 0)
        val estimate = ProjectedRangeTracker.Estimate(measurement, distance,
            ttc?.let { distance / it } ?: 0.0, ttc, 3)
        return ProjectedRiskEngine().evaluate(listOf(person), listOf(estimate), 1000L, 1000L).single().level
    }

    @Test fun measuredDistanceAloneNeverRaisesDanger() {
        assertEquals(ProjectedRiskEngine.Level.UNKNOWN, evaluate(4000.0, null))
        assertEquals(ProjectedRiskEngine.Level.UNKNOWN, evaluate(800.0, null))
        assertEquals(ProjectedRiskEngine.Level.CAUTION, evaluate(800.0, 3.0))
        assertEquals(ProjectedRiskEngine.Level.SAFE, evaluate(800.0, 7.0))
        assertEquals(ProjectedRiskEngine.Level.DANGER, evaluate(4000.0, 2.0))
    }
}
