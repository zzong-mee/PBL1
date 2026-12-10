package com.guideeye.app.vision

import com.guideeye.app.fusion.ProjectedObjectDistance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewMotionLabelsTest {
    private fun target(size: Float) = listOf(
        TwoStageObjectTracker.TrackedDetection(7, Detection(0, .9f, .1f, .1f, .1f + size, .1f + size))
    )

    @Test fun largerAndSmallerBoxesReportApproachAndRetreatWithoutMetricDistance() {
        val labels = PreviewMotionLabels()
        assertTrue(labels.update(target(.2f), emptyList(), 1000, 1000).isEmpty())
        assertEquals("접근 · +50%/s", labels.update(target(.22f), emptyList(), 1200, 1200)[7]?.text)
        assertEquals("이격 · -50%/s", labels.update(target(.198f), emptyList(), 1400, 1400)[7]?.text)
        assertEquals("변화 적음 · +0%/s", labels.update(target(.198f), emptyList(), 1600, 1600)[7]?.text)
    }

    @Test fun recentDistanceScalesTheBoxChangeWithoutWaitingForATofSpeedEstimate() {
        val labels = PreviewMotionLabels()
        val measurement = ProjectedObjectDistance.Measurement(7, 0, 0, 1500.0, 1000, listOf(1, 2), 0)
        assertTrue(labels.update(target(.2f), listOf(measurement), 1000, 1000).isEmpty())
        val approaching = labels.update(target(.22f), emptyList(), 1200, 1200)[7]
        assertEquals("접근 · 추정 +0.75 m/s", approaching?.text)
        assertEquals("1.50 m · TTC 2.0초", approaching?.detail)
        assertEquals("접근 · +50%/s", labels.update(target(.242f), emptyList(), 1400, 1400)[7]?.text)
    }
}
