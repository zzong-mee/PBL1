package com.guideeye.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TofFrameHistoryTest {
    private fun grid(mm: Int, age: Long = 0) = TofGrid(List(64) { mm }, List(64) { 5 }, age)

    @Test fun usesObservationNearestTheCameraFrameEvenAfterNewerGridsArrive() {
        val history = TofFrameHistory()
        history.add(TofGridFrame(grid(900), grid(950, 80), 1000))
        history.add(TofGridFrame(grid(1700), grid(1750), 1350))
        val selected = checkNotNull(history.nearest(1050, 1390))
        assertEquals(900, selected.left.mm.first())
        assertEquals(390L, selected.left.ageAtReceiptMs)
        assertEquals(950, selected.right.mm.first())
        assertEquals(470L, selected.right.ageAtReceiptMs)
        assertNull(history.nearest(1050, 1801))
        history.clear()
        assertNull(history.nearest(1390, 1390))
    }
}
