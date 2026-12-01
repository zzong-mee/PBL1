package com.guideeye.app.audio

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong

internal class SelectiveSpatialPolicy {
    data class Region(
        val id: Int,
        val cells: List<SpatialTarget>,
        val rangeMm: Int,
        val azimuth: Double,
        val elevation: Double,
        val validUntil: Long,
        val observations: Int
    )

    private var regions = emptyList<Region>()
    private var frameAt: Long? = null
    private var nextId = 0

    fun reset() {
        regions = emptyList()
        frameAt = null
        nextId = 0
    }

    fun select(points: List<SpatialTarget>, receivedAt: Long, now: Long, limit: Int): List<Region> {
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
            val range = cells.minOf { it.point.rangeMm }
            val azimuth = cells.map { it.point.azimuthDegrees }.average()
            val elevation = cells.map { it.point.elevationDegrees }.average()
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

    companion object {
        fun intervalMs(rangeMm: Int): Long =
            (180.0 + (rangeMm.coerceIn(200, 4000) - 200) * (1020.0 / 3800)).roundToLong()
    }
}

internal class SelectiveClickSchedule {
    private val lastPlayed = mutableMapOf<Int, Long>()
    private var availableAt = 0L

    fun retain(regions: List<SelectiveSpatialPolicy.Region>) {
        lastPlayed.keys.retainAll(regions.map { it.id }.toSet())
    }

    fun next(regions: List<SelectiveSpatialPolicy.Region>, now: Long, ready: (Int) -> Boolean):
        SelectiveSpatialPolicy.Region? {
        if (now < availableAt) return null
        return regions.asSequence()
            .filter { it.validUntil >= now && ready(it.id) }
            .map { it to (lastPlayed[it.id]?.plus(SelectiveSpatialPolicy.intervalMs(it.rangeMm)) ?: now) }
            .filter { (_, due) -> due <= now }
            .minByOrNull { (_, due) -> due }?.first
    }

    fun played(id: Int, now: Long, durationMs: Long) {
        lastPlayed[id] = now
        availableAt = now + durationMs
    }

    fun reset() {
        lastPlayed.clear()
        availableAt = 0L
    }
}
