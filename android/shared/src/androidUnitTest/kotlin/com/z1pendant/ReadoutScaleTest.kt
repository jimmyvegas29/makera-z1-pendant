package com.z1pendant

import com.z1pendant.ui.isLandscape
import com.z1pendant.ui.isShortLandscape
import com.z1pendant.ui.readoutScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun shortLandscapeWindows() {
        for ((w, h) in listOf(932f to 704f, 1133f to 744f, 1024f to 768f)) assertTrue("$w x $h", isShortLandscape(w, h))
        // The larger iPads (10.2", 10.9", 11", 13") and a 1280 x 800 tablet keep the normal sizes.
        for ((w, h) in listOf(1080f to 810f, 1180f to 820f, 1194f to 834f, 1366f to 1024f, 1280f to 800f)) {
            assertTrue("$w x $h", isLandscape(w, h)); assertFalse("$w x $h", isShortLandscape(w, h))
        }
        // Split View on a landscape iPad: narrower than 840 or taller than wide, so the portrait layout.
        for ((w, h) in listOf(561f to 744f, 748f to 744f, 678f to 768f, 795f to 834f, 981f to 1024f)) assertFalse("$w x $h", isLandscape(w, h))
    }
}
