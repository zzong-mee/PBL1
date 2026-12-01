package com.guideeye.app.fusion

/** Main-screen warning policy after camera classification and per-object ToF association. */
internal object ApproachingObjectDanger {
    fun isCandidate(classId: Int): Boolean = ObjectMobility.classify(classId) == ObjectMobility.Type.TYPE_1

    fun isDanger(estimate: ProjectedRangeTracker.Estimate): Boolean {
        if (!isCandidate(estimate.measurement.classId) || estimate.samples < 3) return false
        val closing = estimate.closingMmPerSecond ?: return false
        val ttc = estimate.ttcSeconds ?: return false
        val filtered = estimate.filteredDistanceMm
        if (!filtered.isFinite() || filtered <= 0 || !closing.isFinite()) return false
        val distance = minOf(estimate.measurement.distanceMm, filtered)
        // Match the established ToF Danger cutoffs on the associated object's track.
        return distance in 1.0..1500.0 && closing >= 800.0 && ttc > 0 && ttc <= 2.0
    }
}
