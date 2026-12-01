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

    @Test fun intervalsAreIndependentAndOldestDueClickGetsTheNextSlot() {
        assertEquals(180L, SelectiveSpatialPolicy.intervalMs(1))
        assertEquals(180L, SelectiveSpatialPolicy.intervalMs(200))
        assertEquals(690L, SelectiveSpatialPolicy.intervalMs(2100))
        assertEquals(1200L, SelectiveSpatialPolicy.intervalMs(4000))

        val regions = SelectiveSpatialPolicy().select(
            listOf(cell(0, 200, 30.0), cell(7, 4000, -10.0)), 0, 0, 2)
        val (near, far) = regions
        val schedule = SelectiveClickSchedule()
        assertEquals(near, schedule.next(regions, 0) { true })
        schedule.played(near.id, 0, 50)
        assertNull(schedule.next(regions, 49) { true })
        assertEquals(far, schedule.next(regions, 50) { true })
        schedule.played(far.id, 50, 50)
        assertNull(schedule.next(regions, 179) { true })
        assertEquals(near, schedule.next(regions, 180) { true })
        schedule.played(near.id, 1100, 50)
        assertEquals(far, schedule.next(regions, 1280) { true })
        assertNull(schedule.next(regions, 3001) { true })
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
