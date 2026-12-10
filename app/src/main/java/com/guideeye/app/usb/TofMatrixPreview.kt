package com.guideeye.app.usb

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.guideeye.app.fusion.CameraTofProjection

class TofMatrixPreview(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val readings = arrayOfNulls<Int>(64)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private var validUntil = -1L

    internal fun show(grid: TofGrid?, receivedAt: Long, orientation: Pair<Int, Boolean>) {
        readings.fill(null)
        validUntil = -1L
        if (grid != null && grid.ageAtReceiptMs in 0..1000 && grid.mm.size == 64 && grid.status.size == 64) {
            val now = SystemClock.elapsedRealtime()
            val deadline = receivedAt + 1000 - grid.ageAtReceiptMs
            if (now in receivedAt..deadline) {
                validUntil = deadline
                grid.mm.forEachIndexed { index, mm ->
                    if (mm != null && mm in 1..4000 && grid.status[index] in listOf(5, 6, 9)) {
                        val (row, col) = CameraTofProjection.orientedZone(index, orientation.first, orientation.second)
                        readings[row * 8 + col] = mm
                    }
                }
                postInvalidateDelayed(deadline - now + 1)
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = minOf(width, height).toFloat()
        if (side <= 0) return
        val cell = side / 8
        val left = (width - side) / 2
        val top = (height - side) / 2
        val fresh = SystemClock.elapsedRealtime() <= validUntil
        paint.textSize = cell * 0.39f
        val baseline = (paint.ascent() + paint.descent()) / 2
        for (index in readings.indices) {
            val x = left + (index % 8) * cell
            val y = top + (index / 8) * cell
            val mm = readings[index].takeIf { fresh }
            paint.color = TofGridColorPalette.backgroundColor(mm)
            canvas.drawRect(x, y, x + cell - 1, y + cell - 1, paint)
            if (cell >= 12f * resources.displayMetrics.density) {
                paint.color = TofGridColorPalette.textColor(mm)
                canvas.drawText(mm?.toString() ?: "—", x + cell / 2, y + cell / 2 - baseline, paint)
            }
        }
    }
}
