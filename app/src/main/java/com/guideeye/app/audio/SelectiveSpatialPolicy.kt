package com.guideeye.app.audio

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.pow

internal enum class DistanceNote(val frequencyHz: Double) {
    DO(523.251), MI(659.255), SOL(783.991), LOW_SOL(391.995);

    companion object {
        private const val NEAR_MM = 700
        private const val FAR_MM = 1400
        private const val HYSTERESIS_MM = 50

        fun forRange(mm: Int, previous: DistanceNote?): DistanceNote {
            val near = when (previous) {
                SOL -> NEAR_MM + HYSTERESIS_MM
                MI, DO -> NEAR_MM - HYSTERESIS_MM
                null, LOW_SOL -> NEAR_MM
            }
            val far = when (previous) {
                DO -> FAR_MM - HYSTERESIS_MM
                SOL, MI -> FAR_MM + HYSTERESIS_MM
                null, LOW_SOL -> FAR_MM
            }
            return when {
                mm <= near -> SOL
                mm <= far -> MI
                else -> DO
            }
        }
    }
}

internal object SweepVolume {
    fun gain(rangeMm: Int): Float {
        val fraction = (rangeMm.coerceIn(200, 4000) - 200) / 3800.0
        // Linear in decibels, giving a continuous perceived drop without a silent far end.
        return 10.0.pow(-16.0 * fraction / 20.0).toFloat()
    }
}

internal class SelectiveSpatialPolicy {
    data class Region(
        val id: Int,
        val cells: List<SpatialTarget>,
        val rangeMm: Int,
        val azimuth: Double,
        val elevation: Double,
        val validUntil: Long,
        val observations: Int,
        val note: DistanceNote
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
                if (match == null) 1 else (match.observations + if (newFrame) 1 else 0).coerceAtMost(4),
                DistanceNote.forRange(range, match?.note)))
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

    fun fillSweepSlots(selected: List<Region>, points: List<SpatialTarget>,
                       now: Long, frameValidUntil: Long, limit: Int): List<Region> {
        if (frameValidUntil < now || selected.size >= limit) return selected
        val measured = points.filter { it.validUntil >= now }.map { sector(it.point.azimuthDegrees, limit) }.toSet()
        val occupied = selected.map { sector(it.azimuth, limit) }.toSet()
        val missing = (0 until limit).filter { it !in occupied }
            .sortedBy { it in measured }
            .take(limit - selected.size)
            .map { lowCue(it, limit, frameValidUntil) }
        return selected + missing
    }

    fun lowCue(sector: Int, limit: Int, validUntil: Long): Region {
        val edge = SelectiveSweep.LEFT_EDGE_DEGREES
        val azimuth = edge - (2 * edge / limit) * (sector + .5)
        return Region(-1 - sector, emptyList(), 0, azimuth, 0.0, validUntil, 0, DistanceNote.LOW_SOL)
    }

    fun sector(azimuth: Double, limit: Int): Int {
        val edge = SelectiveSweep.LEFT_EDGE_DEGREES
        return ((edge - azimuth) / (2 * edge / limit)).toInt().coerceIn(0, limit - 1)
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
    private data class Cue(val planned: SelectiveSpatialPolicy.Region, val at: Long)
    private var startedAt: Long? = null
    private var pending = ArrayDeque<Cue>()
    private var availableAt = 0L

    fun next(regions: List<SelectiveSpatialPolicy.Region>, now: Long,
             onStart: () -> Unit = {},
             fallback: (SelectiveSpatialPolicy.Region) -> SelectiveSpatialPolicy.Region? = { null },
             ready: (SelectiveSpatialPolicy.Region) -> Boolean): SelectiveSpatialPolicy.Region? {
        if (now < availableAt) return null
        val fresh = regions.filter { it.validUntil >= now }.associateBy { it.id }
        val previousStart = startedAt
        if (previousStart == null || (pending.isEmpty() && now >= previousStart + SWEEP_MS)) {
            startedAt = now
            pending = ArrayDeque(fresh.values.sortedByDescending { it.azimuth }.map {
                Cue(it, now + ((LEFT_EDGE_DEGREES - it.azimuth.coerceIn(-LEFT_EDGE_DEGREES, LEFT_EDGE_DEGREES)) *
                    SWEEP_MS / (2 * LEFT_EDGE_DEGREES)).roundToLong())
            })
            if (fresh.isNotEmpty()) onStart()
            if (now < availableAt) return null
        }
        while (pending.isNotEmpty()) {
            val cue = pending.first()
            val live = fresh[cue.planned.id]
            if (live == null && fallback(cue.planned) == null) {
                pending.removeFirst()
                continue
            }
            if (now < cue.at) return null
            val region = live?.takeIf(ready) ?: fallback(cue.planned)?.takeIf(ready)
            if (region != null) {
                pending.removeFirst()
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
