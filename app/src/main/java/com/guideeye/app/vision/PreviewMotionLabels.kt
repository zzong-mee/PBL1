package com.guideeye.app.vision

import com.guideeye.app.fusion.ProjectedObjectDistance
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

class PreviewMotionLabels {
    data class Label(val text: String, val validUntil: Long, val detail: String? = null)
    private data class Box(val classId: Int, val scale: Double, val receivedAt: Long)
    private data class Range(val classId: Int, val meters: Double, val observedAt: Long)
    private val boxes = mutableMapOf<Long, Box>()
    private val ranges = mutableMapOf<Long, Range>()

    fun reset() {
        boxes.clear()
        ranges.clear()
    }

    fun update(tracks: List<TwoStageObjectTracker.TrackedDetection>,
               measurements: List<ProjectedObjectDistance.Measurement>,
               receivedAt: Long, now: Long): Map<Long, Label> {
        val active = tracks.associate { it.trackId to it.detection.classId }
        boxes.keys.retainAll(active.keys)
        ranges.entries.removeAll { (id, range) ->
            active[id] != range.classId || now - range.observedAt > 750
        }
        for (measurement in measurements) {
            if (measurement.distanceMm in 1.0..4000.0 &&
                measurement.observedAtMs in 0..now &&
                active[measurement.trackId] == measurement.classId) {
                ranges[measurement.trackId] =
                    Range(measurement.classId, measurement.distanceMm / 1000.0, measurement.observedAtMs)
            }
        }
        return buildMap {
            for ((id, d) in tracks) {
                val width = (d.right - d.left).toDouble()
                val height = (d.bottom - d.top).toDouble()
                if (width !in 0.0001..1.0 || height !in 0.0001..1.0) {
                    boxes.remove(id)
                    continue
                }
                val current = Box(d.classId, sqrt(width * height), receivedAt)
                val previous = boxes.put(id, current) ?: continue
                val elapsedMs = receivedAt - previous.receivedAt
                if (previous.classId != d.classId || elapsedMs !in 80..700 || now > receivedAt + 750) continue
                val expansionPerSecond = (current.scale / previous.scale - 1.0) * 1000.0 / elapsedMs
                val direction = when {
                    expansionPerSecond >= 0.08 -> "접근"
                    expansionPerSecond <= -0.08 -> "이격"
                    else -> "변화 적음"
                }
                val range = ranges[id]?.takeIf { abs(receivedAt - it.observedAt) <= 250 }
                // Perspective approximation: apparent scale is inversely proportional to range.
                val motion = if (range != null) {
                    "추정 %+.2f m/s".format(Locale.ROOT, range.meters * expansionPerSecond)
                } else {
                    "%+.0f%%/s".format(Locale.ROOT, expansionPerSecond * 100.0)
                }
                val detail = range?.let {
                    val distance = "%.2f m".format(Locale.ROOT, it.meters)
                    if (expansionPerSecond >= 0.08)
                        "$distance · TTC %.1f초".format(Locale.ROOT, 1.0 / expansionPerSecond)
                    else distance
                }
                put(id, Label("$direction · $motion", receivedAt + 750, detail))
            }
        }
    }
}
