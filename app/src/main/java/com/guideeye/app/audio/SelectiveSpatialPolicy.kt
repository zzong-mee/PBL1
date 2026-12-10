package com.guideeye.app.audio

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.pow

internal object SweepVolume {
    fun gain(rangeMm: Int): Float {
        val fraction = (rangeMm.coerceIn(200, 4000) - 200) / 3800.0
        val proximity = 1.0 - fraction
        // Steepen the dB change near the wearer while keeping the same far-end gain.
        val attenuationDb = 16.0 * (1.0 - proximity * proximity)
        return 10.0.pow(-attenuationDb / 20.0).toFloat()
    }
}

internal data class PriorityPerson(
    val trackId: Long, val sensor: String, val zones: Set<Int>, val rangeMm: Int,
    val azimuth: Double, val elevation: Double, val validUntil: Long,
    val cameraReceivedAt: Long = -1L
)

internal class SelectiveSpatialPolicy(private val nearestSurface: Boolean = false) {
    data class Region(
        val id: Int,
        val cells: List<SpatialTarget>,
        val rangeMm: Int,
        val azimuth: Double,
        val elevation: Double,
        val validUntil: Long,
        val observations: Int,
        val isPerson: Boolean = false
    )

    private var regions = emptyList<Region>()
    private var frameAt: Long? = null
    private var nextId = 0
    private var personId: Pair<Long, Int>? = null

    fun reset() {
        regions = emptyList()
        frameAt = null
        nextId = 0
        personId = null
    }

    fun select(points: List<SpatialTarget>, receivedAt: Long, now: Long, limit: Int,
               person: PriorityPerson? = null): List<Region> {
        val pending = points.filter { it.validUntil >= now && it.point.rangeMm in 1..4000 }.toMutableList()
        val previous = regions.filter { it.validUntil >= now }.toMutableList()
        val updated = mutableListOf<Region>()
        val newFrame = receivedAt != frameAt
        while (pending.isNotEmpty()) {
            val cells = mutableListOf(pending.removeAt(0))
            var index = 0
            while (index < cells.size) {
                val current = cells[index++]
                val neighbors = pending.filter { adjacent(current, it) }
                cells.addAll(neighbors)
                pending.removeAll(neighbors.toSet())
            }
            val closest = cells.minWith(compareBy<SpatialTarget> { it.point.rangeMm }
                .thenBy { abs(it.point.azimuthDegrees) + abs(it.point.elevationDegrees) }
                .thenBy { it.sensor }.thenBy { it.point.zone }).point
            val range = closest.rangeMm
            val azimuth = if (nearestSurface) closest.azimuthDegrees else cells.map { it.point.azimuthDegrees }.average()
            val elevation = if (nearestSurface) closest.elevationDegrees else cells.map { it.point.elevationDegrees }.average()
            val keys = cells.map { it.sensor to it.point.zone }.toSet()
            val match = previous.filter { abs(it.rangeMm - range) <= 400 }
                .maxByOrNull { region -> region.cells.count { (it.sensor to it.point.zone) in keys } }
                ?.takeIf { region -> region.cells.any { (it.sensor to it.point.zone) in keys } }
            previous.remove(match)
            updated.add(Region(match?.id ?: nextId++, cells, range, azimuth, elevation,
                cells.minOf { it.validUntil },
                if (match == null) 1 else (match.observations + if (newFrame) 1 else 0).coerceAtMost(4)))
        }
        regions = updated
        frameAt = receivedAt
        if (nearestSurface) {
            val nearest = updated.sortedBy { it.rangeMm }
            val priority = person?.takeIf { it.validUntil >= now }
            if (priority == null || limit == 0) {
                personId = null
                return nearest.take(limit)
            }
            val id = personId?.takeIf { it.first == priority.trackId }?.second
                ?: nextId++.also { personId = priority.trackId to it }
            val personRegion = Region(id, emptyList(), priority.rangeMm, priority.azimuth, priority.elevation,
                priority.validUntil, 1, isPerson = true)
            val otherRegions = nearest.filterNot { region ->
                region.cells.any { it.sensor == priority.sensor && it.point.zone in priority.zones }
            }
            return listOf(personRegion) + otherRegions.take(limit - 1)
        }
        val available = updated.toMutableList()
        val selected = mutableListOf<Region>()
        while (selected.size < limit && available.isNotEmpty()) {
            val best = available.minBy { candidate ->
                val separation = selected.minOfOrNull {
                    hypot(candidate.azimuth - it.azimuth, candidate.elevation - it.elevation)
                } ?: 0.0
                candidate.rangeMm - 120 * (candidate.observations - 1) -
                    30 * separation.coerceAtMost(20.0)
            }
            selected.add(best)
            available.remove(best)
        }
        return selected
    }

    private fun adjacent(a: SpatialTarget, b: SpatialTarget): Boolean {
        if (abs(a.point.rangeMm - b.point.rangeMm) > 200) return false
        if (a.sensor == b.sensor) {
            return abs(a.point.zone / 8 - b.point.zone / 8) +
                abs(a.point.zone % 8 - b.point.zone % 8) == 1
        }
        return hypot(a.point.azimuthDegrees - b.point.azimuthDegrees,
            a.point.elevationDegrees - b.point.elevationDegrees) <= 7.0
    }

}

internal class SelectiveSweep {
    private data class Cue(val id: Int, val at: Long)
    private var startedAt: Long? = null
    private var pending = ArrayDeque<Cue>()
    private var availableAt = 0L

    fun next(regions: List<SelectiveSpatialPolicy.Region>, now: Long,
             onScheduled: (Long) -> Unit = {},
             ready: (SelectiveSpatialPolicy.Region) -> Boolean): SelectiveSpatialPolicy.Region? {
        if (now < availableAt) return null
        val fresh = regions.filter { it.validUntil >= now }.associateBy { it.id }
        val previousStart = startedAt
        if (previousStart == null || (pending.isEmpty() && now >= previousStart + SWEEP_MS)) {
            startedAt = now
            pending = ArrayDeque(fresh.values.sortedByDescending { it.azimuth }.map {
                Cue(it.id, now + ((LEFT_EDGE_DEGREES - it.azimuth.coerceIn(-LEFT_EDGE_DEGREES, LEFT_EDGE_DEGREES)) *
                    SWEEP_MS / (2 * LEFT_EDGE_DEGREES)).roundToLong())
            })
        }
        while (pending.isNotEmpty()) {
            val cue = pending.first()
            val region = fresh[cue.id]
            if (region == null) {
                pending.removeFirst()
                continue
            }
            if (now < cue.at) return null
            if (ready(region)) {
                pending.removeFirst()
                onScheduled(cue.at)
                return region
            }
            if (now < checkNotNull(startedAt) + SWEEP_MS) return null
            pending.removeFirst()
        }
        return null
    }

    fun played(now: Long, spacingMs: Long) {
        availableAt = now + spacingMs
    }

    fun reset() {
        startedAt = null
        pending.clear()
        availableAt = 0L
    }

    companion object {
        const val SWEEP_MS = 1000L
        const val LEFT_EDGE_DEGREES = 50.0
    }
}
