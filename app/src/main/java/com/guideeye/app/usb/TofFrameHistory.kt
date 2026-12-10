package com.guideeye.app.usb

import kotlin.math.abs

/** Holds recent sensor observations so an inference callback can use the grid nearest its input frame. */
internal class TofFrameHistory {
    private val frames = ArrayDeque<TofGridFrame>()

    fun add(frame: TofGridFrame) {
        if (frames.lastOrNull()?.receivedAt?.let { frame.receivedAt <= it } == true) return
        frames.addLast(frame)
        while (frames.size > 8 || frame.receivedAt - frames.first().receivedAt > 750) frames.removeFirst()
    }

    fun clear() = frames.clear()

    fun nearest(visionAt: Long, now: Long): TofGridFrame? {
        if (visionAt !in 0..now || now - visionAt > 750) return null
        fun nearestSensor(gridOf: (TofGridFrame) -> TofGrid): TofGrid? =
            frames.asSequence().mapNotNull { frame ->
                val grid = gridOf(frame)
                val observed = frame.receivedAt - grid.ageAtReceiptMs
                if (grid.ageAtReceiptMs !in 0..750 || frame.receivedAt !in 0..now ||
                    observed !in 0..now || now - observed > 750 || abs(visionAt - observed) > 250) null
                else grid.copy(ageAtReceiptMs = now - observed)
            }.minWithOrNull(compareBy<TofGrid> { abs(visionAt - (now - it.ageAtReceiptMs)) }
                .thenBy { it.ageAtReceiptMs })
        val left = nearestSensor { it.left }
        val right = nearestSensor { it.right }
        if (left == null && right == null) return null
        val unavailable = TofGrid(emptyList(), emptyList(), Long.MAX_VALUE)
        return TofGridFrame(left ?: unavailable, right ?: unavailable, now)
    }
}
