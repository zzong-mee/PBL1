package com.guideeye.app.fusion

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApproachingObjectDangerTest {
    private fun estimate(classId: Int = 0, distance: Double = 1500.0, closing: Double? = 800.0,
                         ttc: Double? = 2.0, samples: Int = 3) =
        ProjectedRangeTracker.Estimate(
            ProjectedObjectDistance.Measurement(1, classId, 0, distance, 1000, listOf(0, 1), 0),
            distance, closing, ttc, samples)

    @Test fun onlyExistingMobileClassesEnterTheWarningPath() {
        assertTrue(ApproachingObjectDanger.isCandidate(0))
        assertTrue(ApproachingObjectDanger.isCandidate(2))
        assertFalse(ApproachingObjectDanger.isCandidate(56))
        assertFalse(ApproachingObjectDanger.isCandidate(80))
        assertFalse(ApproachingObjectDanger.isDanger(estimate(classId = 56)))
    }

    @Test fun requiresConfirmedClosingSpeedRangeAndTimeToContact() {
        assertTrue(ApproachingObjectDanger.isDanger(estimate()))
        assertFalse(ApproachingObjectDanger.isDanger(estimate(samples = 2)))
        assertFalse(ApproachingObjectDanger.isDanger(estimate(closing = -800.0)))
        assertFalse(ApproachingObjectDanger.isDanger(estimate(closing = 799.0)))
        assertFalse(ApproachingObjectDanger.isDanger(estimate(ttc = null)))
        assertFalse(ApproachingObjectDanger.isDanger(estimate(ttc = 2.01)))
        assertFalse(ApproachingObjectDanger.isDanger(estimate(distance = 1501.0)))
    }
}
