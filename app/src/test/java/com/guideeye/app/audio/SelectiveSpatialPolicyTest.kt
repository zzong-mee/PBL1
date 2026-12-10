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
        var scheduledAt = -1L
        assertEquals(at(49.0), sweep.next(regions, 80, onScheduled = { scheduledAt = it }) { true })
        assertEquals(10L, scheduledAt)
        sweep.played(80, 80)
        assertNull(sweep.next(regions, 999) { true })
        assertEquals(at(-50.0), sweep.next(regions, 1000) { true })
        sweep.played(1000, 80)
        assertNull(sweep.next(regions, 1079) { true })
        assertEquals(at(50.0), sweep.next(regions, 1080) { true })
    }

    @Test fun volumeChangesContinuouslyAndGetsQuieterWithDistance() {
        assertEquals(1f, SweepVolume.gain(1), 0.0001f)
        assertEquals(1f, SweepVolume.gain(200), 0.0001f)
        assertEquals(0.158489f, SweepVolume.gain(4000), 0.0001f)
        assertEquals(SweepVolume.gain(4000), SweepVolume.gain(5000), 0.0001f)
        assertTrue((200 until 4000).all { SweepVolume.gain(it) >= SweepVolume.gain(it + 1) })
        assertEquals(0.49938f, SweepVolume.gain(1000), 0.001f)
        assertEquals(0.26418f, SweepVolume.gain(2000), 0.001f)
        assertTrue(SweepVolume.gain(200) - SweepVolume.gain(300) >
            SweepVolume.gain(3000) - SweepVolume.gain(3100))
        assertTrue(kotlin.math.abs(SweepVolume.gain(1400) - SweepVolume.gain(1401)) < .001f)
    }

    @Test fun reservesOneSlotForPersonAndAvoidsRepeatingTheirCluster() {
        val policy = SelectiveSpatialPolicy(nearestSurface = true)
        val points = listOf(cell(0, 400, 40.0), cell(2, 600, 25.0), cell(4, 800, 10.0),
            cell(6, 2100, -20.0), cell(7, 2150, -24.0))
        val person = PriorityPerson(9, "A", setOf(6, 7), 2125, -22.0, 3.0, 100)
        val selected = policy.select(points, 10, 10, 3, person)
        assertEquals(listOf(2125, 400, 600), selected.map { it.rangeMm })
        assertEquals(listOf(true, false, false), selected.map { it.isPerson })
        assertEquals(-22.0, selected.first().azimuth, 0.001)
        assertEquals(selected.first().id, policy.select(points, 20, 20, 3, person).first().id)
        assertEquals(listOf(400, 600, 800), policy.select(points, 110, 110, 3, person).map { it.rangeMm })

        val closePerson = person.copy(zones = setOf(0), rangeMm = 400)
        assertEquals(listOf(400, 600, 800), policy.select(points, 30, 30, 3, closePerson).map { it.rangeMm })
    }

    @Test fun nearestSurfaceSelectsUpToThreeClustersAndUsesTheClosestCellDirection() {
        val policy = SelectiveSpatialPolicy(nearestSurface = true)
        val points = listOf(
            cell(0, 730, 38.0), cell(1, 600, 30.0), cell(3, 1100, 10.0),
            cell(5, 1500, -10.0), cell(7, 1700, -35.0)
        )
        val selected = policy.select(points, 0, 0, 3)
        assertEquals(listOf(600, 1100, 1500), selected.map { it.rangeMm })
        assertEquals(2, selected.first().cells.size)
        assertEquals(30.0, selected.first().azimuth, 0.001)
        assertEquals(1, policy.select(points.take(2), 1, 1, 3).size)
        assertTrue(policy.select(emptyList(), 2, 2, 3).isEmpty())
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

    @Test fun sustainedRegionOutranksSlightlyCloserNewRegion() {
        val policy = SelectiveSpatialPolicy()
        val persistent = cell(0, 650, 20.0)
        policy.select(listOf(persistent), 10, 10, 1)
        val result = policy.select(listOf(cell(7, 570, -15.0), persistent), 20, 20, 1)
        assertEquals(650, result.single().rangeMm)
    }
}
