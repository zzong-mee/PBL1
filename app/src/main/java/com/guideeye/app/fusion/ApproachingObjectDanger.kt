package com.guideeye.app.fusion

/** Main-screen warning policy after camera classification and per-object ToF association. */
internal object ApproachingObjectDanger {
    fun isCandidate(classId: Int): Boolean = ObjectMobility.classify(classId) == ObjectMobility.Type.TYPE_1

}
