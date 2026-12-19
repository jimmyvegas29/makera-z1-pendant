package com.z1pendant

import com.z1pendant.ui.readoutScale
import org.junit.Assert.assertEquals
import org.junit.Test

/** The readout's big number shrinks to fit its space instead of breaking in two (Galaxy Z Fold, 2026-12-12). */
class ReadoutScaleTest {
    @Test fun fitsAsIs() {
        assertEquals(1f, readoutScale(room = 500, need = 400), 0f)
        assertEquals("exactly", 1f, readoutScale(room = 400, need = 400), 0f)
        assertEquals("no limit", 1f, readoutScale(room = Int.MAX_VALUE, need = 400), 0f)
    }

    @Test fun shrinksToFit() {
        assertEquals(0.75f, readoutScale(room = 300, need = 400), 1e-6f)
    }

    @Test fun neverTiny() {
        assertEquals(0.33f, readoutScale(room = 10, need = 400), 1e-6f)
    }
}
