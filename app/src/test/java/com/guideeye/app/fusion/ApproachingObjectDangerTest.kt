package com.guideeye.app.fusion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApproachingObjectDangerTest {
    @Test fun onlyExistingMobileClassesEnterTheWarningPath() {
        assertTrue(ApproachingObjectDanger.isCandidate(0))
        assertTrue(ApproachingObjectDanger.isCandidate(2))
        assertFalse(ApproachingObjectDanger.isCandidate(56))
        assertFalse(ApproachingObjectDanger.isCandidate(80))
    }

    @Test fun separatesTheTtcThresholdsAndUnknown() {
        val level = TtcRiskPolicy::classify
        assertEquals(TtcRiskPolicy.Level.DANGER, level(2.0, false))
        assertEquals(TtcRiskPolicy.Level.CAUTION, level(2.01, false))
        assertEquals(TtcRiskPolicy.Level.CAUTION, level(6.0, false))
        assertEquals(TtcRiskPolicy.Level.SAFE, level(6.01, false))
        assertEquals(TtcRiskPolicy.Level.CAUTION, level(1.0, true))
        assertEquals(TtcRiskPolicy.Level.SAFE, level(8.0, true))
        for (unknown in listOf(null, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(TtcRiskPolicy.Level.UNKNOWN, level(unknown, false))
            assertNull(TtcRiskPolicy.warningDanger(unknown))
        }
    }
}
