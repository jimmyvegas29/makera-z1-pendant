package com.z1pendant

import com.z1pendant.platform.is24HourPattern
import com.z1pendant.ui.clockAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The job's "Done at" (12- or 24-hour, as the phone is set). */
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

    /** iOS tells by the pattern of the region's hour format. */
    @Test fun patternWithoutADayPeriodIs24Hour() {
        assertTrue(is24HourPattern("HH"))
        assertTrue("text in quotes doesn't count", is24HourPattern("HH 'Uhr', 'ab'"))
        assertFalse("English", is24HourPattern("h a"))
        assertFalse("day period first", is24HourPattern("a h"))
        assertFalse("Traditional Chinese", is24HourPattern("Bh時"))
        assertFalse(is24HourPattern("h b"))
    }
}
