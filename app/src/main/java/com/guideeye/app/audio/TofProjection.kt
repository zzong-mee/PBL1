package com.guideeye.app.audio

import com.guideeye.app.fusion.CameraTofProjection
import com.guideeye.app.fusion.TofOrientationSettings
import com.guideeye.app.usb.TofGrid
import com.guideeye.app.usb.TofGridFrame
import kotlin.math.*

/** Calibration must be supplied explicitly. No A/B-to-fixed-angle substitution. */
data class TofMount(val yawDegrees: Double, val pitchDegrees: Double,
    val horizontalFovDegrees: Double, val verticalFovDegrees: Double,
    val quarterTurns: Int, val mirrorColumns: Boolean) {
    init {
        require(yawDegrees.isFinite() && yawDegrees in -180.0..180.0)
        require(pitchDegrees.isFinite() && pitchDegrees in -90.0..90.0)
        require(horizontalFovDegrees in 1.0..120.0 && verticalFovDegrees in 1.0..120.0)
        require(quarterTurns in 0..3)
    }
}
data class TofPoint(val zone: Int, val rangeMm: Int, val azimuthDegrees: Double,
                    val elevationDegrees: Double)
object TofProjection {
    fun measuredTargets(frame: TofGridFrame, orientation: TofOrientationSettings,
                        elapsedSinceReceiptMs: Long): List<SpatialTarget> =
        measuredTargets(frame, orientation.orientations, orientation.swap, elapsedSinceReceiptMs)

    fun measuredTargets(frame: TofGridFrame, a: TofMount, b: TofMount, swapped: Boolean,
                        elapsedSinceReceiptMs: Long): List<SpatialTarget> =
        measuredTargets(frame, listOf(a.quarterTurns to a.mirrorColumns,
            b.quarterTurns to b.mirrorColumns), swapped, elapsedSinceReceiptMs)

    private fun measuredTargets(frame: TofGridFrame, orientations: List<Pair<Int, Boolean>>,
                                swapped: Boolean, elapsedSinceReceiptMs: Long): List<SpatialTarget> =
        listOf(frame.left, frame.right).flatMapIndexed { sensor, grid ->
            val (turns, mirror) = orientations[sensor]
            if (!fresh(grid, elapsedSinceReceiptMs)) return@flatMapIndexed emptyList()
            grid.mm.mapIndexedNotNull { index, distance ->
                if (distance == null || !valid(distance, grid.status[index])) return@mapIndexedNotNull null
                val (row, col) = CameraTofProjection.orientedZone(index, turns, mirror)
                val direction = CameraTofProjection.direction(sensor, swapped, row + .5, col + .5,
                    distance.toDouble()) ?: return@mapIndexedNotNull null
                SpatialTarget(if (sensor == 0) "A" else "B",
                    TofPoint(index, distance, direction.azimuthLeftDegrees, direction.elevationDegrees),
                    frame.receivedAt + 1000 - grid.ageAtReceiptMs)
            }
        }

    private fun fresh(grid: TofGrid, elapsed: Long): Boolean {
        require(grid.mm.size == 64 && grid.status.size == 64)
        return elapsed >= 0 && grid.ageAtReceiptMs in 0..1000 && elapsed <= 1000 - grid.ageAtReceiptMs
    }

    private fun valid(distance: Int, status: Int?): Boolean =
        distance in 1..4000 && (status == 5 || status == 6 || status == 9)

    fun project(grid: TofGrid, mount: TofMount, elapsedSinceReceiptMs: Long): List<TofPoint> {
        if (!fresh(grid, elapsedSinceReceiptMs)) return emptyList()
        val yaw=Math.toRadians(mount.yawDegrees); val pitch=Math.toRadians(mount.pitchDegrees)
        return grid.mm.mapIndexedNotNull { index, distance ->
            if (distance==null || !valid(distance, grid.status[index])) return@mapIndexedNotNull null
            var row=index/8; var col=index%8
            repeat(mount.quarterTurns) { val old=row; row=col; col=7-old }
            if (mount.mirrorColumns) col=7-col
            // Rectilinear nominal-FoV model, zone center ray; not calibrated optical intrinsics.
            val y=(1.0-2.0*(col+.5)/8)*tan(Math.toRadians(mount.horizontalFovDegrees/2))
            val z=(1.0-2.0*(row+.5)/8)*tan(Math.toRadians(mount.verticalFovDegrees/2))
            val xp=cos(pitch)-z*sin(pitch)
            val zp=sin(pitch)+z*cos(pitch)
            val x=xp*cos(yaw)-y*sin(yaw)
            val rotatedY=xp*sin(yaw)+y*cos(yaw)
            TofPoint(index,distance,Math.toDegrees(atan2(rotatedY,x)),
                Math.toDegrees(atan2(zp,sqrt(x*x+rotatedY*rotatedY))))
        }
    }
}
