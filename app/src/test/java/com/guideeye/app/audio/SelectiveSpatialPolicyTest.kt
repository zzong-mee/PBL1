package com.guideeye.app.audio

import com.guideeye.app.usb.TofGrid
import com.guideeye.app.usb.TofGridFrame
import org.junit.Assert.*
import org.junit.Test

class SelectiveSpatialPolicyTest {
    private fun cell(zone: Int, mm: Int, azimuth: Double, sensor: String = "A", until: Long = 3000) =
        SpatialTarget(sensor, TofPoint(zone, mm, azimuth, 5.0), until)

    @Test fun joinsAdjacentCellsAcrossTheSensorSeamButSeparatesDepthDiscontinuity() {
        val regions = SelectiveSpatialPolicy().select(listOf(
            cell(6, 500, 8.0), cell(7, 550, 2.5),
            cell(0, 530, -2.5, "B"), cell(8, 1800, -3.0, "B")
        ), 10, 10, 5)
        assertEquals(2, regions.size)
        assertEquals(3, regions.first().cells.size)
        assertEquals(500, regions.first().rangeMm)
        assertEquals(5.0, regions.first().elevation, 0.001)
    }

    @Test fun countsDistinctFramesAndPrefersDirectionDiversity() {
        val policy = SelectiveSpatialPolicy()
        val points = listOf(cell(0, 500, 30.0), cell(2, 580, 27.0), cell(7, 710, -10.0))
        val first = policy.select(points, 10, 10, 2)
        assertEquals(listOf(500, 710), first.map { it.rangeMm })
        assertEquals(1, policy.select(points, 10, 20, 2).first().observations)
        val next = policy.select(points, 40, 40, 1).single()
        assertEquals(first.first().id, next.id)
        assertEquals(2, next.observations)
        assertTrue(policy.select(points, 40, 3001, 5).isEmpty())
    }

    @Test fun sweepsLeftToRightOnceInOneSecondAndSerializesNearbyCues() {
        val regions = SelectiveSpatialPolicy().select(listOf(
            cell(0, 600, 50.0), cell(3, 500, 49.0), cell(7, 300, -50.0)
        ), 0, 0, 5)
        fun at(angle: Double) = regions.single { it.azimuth == angle }
        val sweep = SelectiveSweep()
        assertEquals(at(50.0), sweep.next(regions, 0) { true })
        sweep.played(0, 80)
        assertNull(sweep.next(regions, 79) { true })
        assertEquals(at(49.0), sweep.next(regions, 80) { true })
        sweep.played(80, 80)
        assertNull(sweep.next(regions, 999) { true })
        assertEquals(at(-50.0), sweep.next(regions, 1000) { true })
        sweep.played(1000, 80)
        assertNull(sweep.next(regions, 1079) { true })
        assertEquals(at(50.0), sweep.next(regions, 1080) { true })
    }

    @Test fun startCuePlaysOncePerSweepAndPrecedesTheLeftmostNote() {
        val regions = SelectiveSpatialPolicy().select(listOf(cell(0, 500, 50.0)), 0, 0, 1)
        val sweep = SelectiveSweep()
        var starts = 0
        fun next(now: Long) = sweep.next(regions, now, onStart = {
            starts++
            sweep.played(now, 65)
        }) { true }
        assertNull(next(0))
        assertEquals(1, starts)
        assertNull(next(64))
        assertEquals(regions.single(), next(65))
        assertNull(next(999))
        assertEquals(1, starts)
        assertNull(next(1000))
        assertEquals(2, starts)
        assertEquals(regions.single(), next(1065))
    }

    @Test fun volumeChangesContinuouslyAndGetsQuieterWithDistance() {
        assertEquals(1f, SweepVolume.gain(1), 0.0001f)
        assertEquals(1f, SweepVolume.gain(200), 0.0001f)
        assertEquals(0.158489f, SweepVolume.gain(4000), 0.0001f)
        assertEquals(SweepVolume.gain(4000), SweepVolume.gain(5000), 0.0001f)
        assertTrue((200 until 4000).all { SweepVolume.gain(it) > SweepVolume.gain(it + 1) })
        assertTrue(kotlin.math.abs(SweepVolume.gain(1400) - SweepVolume.gain(1401)) < .001f)
    }

    @Test fun freshSweepFillsFiveSlotsEvenWithMeasuredPointsAcrossAllSectors() {
        val policy = SelectiveSpatialPolicy()
        val points = (0..4).map { cell(it, 800, 40.0 - it * 20) }
        val selected = policy.select(points, 0, 0, 5)
        assertEquals(1, selected.size)
        val mixed = policy.fillSweepSlots(selected, points, 0, 100, 5)
        assertEquals(5, mixed.size)
        assertEquals(4, mixed.count { it.note == DistanceNote.LOW_SOL })
        assertEquals(selected, policy.fillSweepSlots(selected, points, 101, 100, 5))
        assertEquals(5, policy.fillSweepSlots(emptyList(), emptyList(), 0, 100, 5).size)
        val four = (0..3).map { selected.single().copy(id = it, azimuth = 40.0 - it * 20) }
        assertEquals(1, policy.fillSweepSlots(four, points, 0, 100, 5).count { it.note == DistanceNote.LOW_SOL })
    }

    @Test fun disappearingPlannedRegionPlaysLowNoteAtItsSlot() {
        val policy = SelectiveSpatialPolicy()
        val region = policy.select(listOf(cell(0, 500, 0.0)), 0, 0, 1).single()
        val sweep = SelectiveSweep()
        assertNull(sweep.next(listOf(region), 0) { true })
        val replacement = sweep.next(emptyList(), 500, fallback = {
            policy.lowCue(policy.sector(it.azimuth, 5), 5, 1000)
        }) { true }
        assertEquals(DistanceNote.LOW_SOL, replacement?.note)
        assertEquals(0.0, checkNotNull(replacement).azimuth, 0.001)
    }

    @Test fun discardsExpiredCuesBeforePlayback() {
        val regions = SelectiveSpatialPolicy().select(
            listOf(cell(0, 500, 20.0, until = 100), cell(7, 800, -25.0)), 0, 0, 5)
        val sweep = SelectiveSweep()
        assertNull(sweep.next(regions, 0) { true })
        assertNull(sweep.next(regions, 300) { true })
        assertEquals(-25.0, sweep.next(regions, 750) { true }!!.azimuth, 0.001)
    }

    @Test fun measuredDirectionUsesOverlayMountSwapAndFreshness() {
        val grid = TofGrid(List(64) { if (it == 27) 1000 else null },
            List(64) { if (it == 27) 5 else null }, 30)
        val empty = TofGrid(List(64) { null }, List(64) { null }, 0)
        val frame = TofGridFrame(grid, empty, 100)
        val mount = TofMount(0.0, 0.0, 45.0, 45.0, 0, false)
        fun target(swap: Boolean, orientation: TofMount = mount) =
            TofProjection.measuredTargets(frame, orientation, mount, swap, 10).single()
        val left = target(false)
        assertTrue(left.point.azimuthDegrees > 0)
        assertTrue(target(true).point.azimuthDegrees < 0)
        assertTrue(left.point.elevationDegrees > 0)
        assertTrue(target(false, mount.copy(quarterTurns = 2)).point.elevationDegrees < 0)
        assertEquals(1070L, left.validUntil)
        assertTrue(TofProjection.measuredTargets(frame, mount, mount, false, 971).isEmpty())
    }

    @Test fun nearerRegionsUseHigherNotesAtTheNominalBoundaries() {
        val policy = SelectiveSpatialPolicy()
        val regions = policy.select(listOf(cell(0, 700, 20.0), cell(3, 1400, 0.0),
            cell(7, 1401, -20.0)), 10, 10, 5)
        assertEquals(listOf(DistanceNote.SOL, DistanceNote.MI, DistanceNote.DO),
            regions.sortedBy { it.rangeMm }.map { it.note })
    }

    @Test fun trackedRegionKeepsItsNoteThroughSmallRangeChanges() {
        val policy = SelectiveSpatialPolicy()
        fun note(mm: Int, time: Long) =
            policy.select(listOf(cell(0, mm, 20.0)), time, time, 1).single().note
        assertEquals(DistanceNote.SOL, note(700, 10))
        assertEquals(DistanceNote.SOL, note(740, 20))
        assertEquals(DistanceNote.MI, note(751, 30))
        assertEquals(DistanceNote.MI, note(675, 40))
        assertEquals(DistanceNote.SOL, note(650, 50))
        assertEquals(DistanceNote.MI, note(1400, 60))
        assertEquals(DistanceNote.MI, note(1440, 70))
        assertEquals(DistanceNote.DO, note(1451, 80))
        assertEquals(DistanceNote.DO, note(1370, 90))
        assertEquals(DistanceNote.MI, note(1350, 100))
    }

    @Test fun sustainedRegionOutranksSlightlyCloserNewRegion() {
        val policy = SelectiveSpatialPolicy()
        val persistent = cell(0, 650, 20.0)
        policy.select(listOf(persistent), 10, 10, 1)
        val result = policy.select(listOf(cell(7, 570, -15.0), persistent), 20, 20, 1)
        assertEquals(650, result.single().rangeMm)
    }
}
