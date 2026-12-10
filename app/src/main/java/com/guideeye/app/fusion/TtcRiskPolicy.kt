package com.guideeye.app.fusion

/** Main-screen alert bands. TTC is an approach estimate and can be unavailable. */
internal object TtcRiskPolicy {
    enum class Level { UNKNOWN, SAFE, CAUTION, DANGER }

    fun classify(ttcSeconds: Double?, visualOnly: Boolean = false): Level = when {
        ttcSeconds == null || !ttcSeconds.isFinite() || ttcSeconds <= 0.0 -> Level.UNKNOWN
        ttcSeconds <= 2.0 && !visualOnly -> Level.DANGER
        ttcSeconds <= 6.0 -> Level.CAUTION
        else -> Level.SAFE
    }

    fun warningDanger(ttcSeconds: Double?, visualOnly: Boolean = false): Boolean? =
        when (classify(ttcSeconds, visualOnly)) {
            Level.DANGER -> true
            Level.CAUTION -> false
            Level.SAFE, Level.UNKNOWN -> null
        }
}
