package com.z1pendant

import com.z1pendant.util.Backoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackoffTest {
    /** Polled every 200 ms like the status: at once, then after 3, 6 and 12 s, then never again. */
    @Test fun triesAFewTimesThenGivesUp() {
        val b = Backoff(firstWaitMs = 3_000, tries = 4)
        val at = (0L..3_600_000L step 200).filter { now -> b.due(now).also { if (it) b.tried(now) } }
        assertEquals(listOf(0L, 3_000L, 9_000L, 21_000L), at)
    }

    @Test fun resetStartsOver() {
        val b = Backoff(firstWaitMs = 3_000, tries = 1)
        b.tried(1_000); assertFalse(b.due(1_000_000))
        b.reset(); assertTrue(b.due(1_001)); assertEquals(0, b.count)
    }
}
