package com.z1pendant

import com.z1pendant.ui.clockAt
import com.z1pendant.ui.paceText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The job's "Done at" (12- or 24-hour, as the phone is set) and the pace under the time left. */
class JobClockTest {
    private fun at(h: Int, m: Int) = h * 3600L + m * 60

    @Test fun twelveHour() {
        assertEquals("10:29" to "pm", clockAt(at(22, 15), 14 * 60, h24 = false))
        assertEquals("12:05" to "am", clockAt(at(23, 50), 15 * 60, h24 = false))
        assertEquals("12:00" to "pm", clockAt(at(11, 30), 30 * 60, h24 = false))
    }

    @Test fun twentyFourHour() {
        assertEquals("22:29" to "", clockAt(at(22, 15), 14 * 60, h24 = true))
        assertEquals("past midnight", "00:05" to "", clockAt(at(23, 50), 15 * 60, h24 = true))
        assertEquals("09:07" to "", clockAt(at(9, 0), 7 * 60, h24 = true))
    }

    @Test fun pace() {
        assertNull("on the estimate (and before there's enough to tell)", paceText(1.0))
        assertNull("within 5 %", paceText(1.04))
        assertEquals("8% slow", paceText(1.08))
        assertEquals("12% fast", paceText(0.88))
        // Once shown, it stays down to 3 %, so it doesn't flicker on and off at 5 %.
        assertEquals("4% slow", paceText(1.04, showing = true))
        assertEquals("3% fast", paceText(0.97, showing = true))
        assertNull(paceText(1.02, showing = true))
    }
}
