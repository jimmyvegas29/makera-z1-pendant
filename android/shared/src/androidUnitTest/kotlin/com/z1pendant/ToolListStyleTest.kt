package com.z1pendant

import com.z1pendant.ui.ToolListStyle
import com.z1pendant.ui.toolListStyle
import org.junit.Assert.assertEquals
import org.junit.Test

/** The job's tool list: one line for one tool, collapsible on a phone, always open on a tablet. */
class ToolListStyleTest {
    @Test fun oneToolIsOneLine() {
        // Collapsed and opened showed the same for a one-tool job (2026-12-11 on the tablet): no toggle.
        assertEquals(ToolListStyle.ONE, toolListStyle(1, wide = false, tapped = false))
        assertEquals(ToolListStyle.ONE, toolListStyle(1, wide = false, tapped = true))
        assertEquals(ToolListStyle.ONE, toolListStyle(1, wide = true, tapped = false))
    }

    @Test fun phoneCollapsesTabletShowsAll() {
        assertEquals(ToolListStyle.COLLAPSED, toolListStyle(3, wide = false, tapped = false))
        assertEquals(ToolListStyle.FULL, toolListStyle(3, wide = false, tapped = true))
        assertEquals(ToolListStyle.FULL, toolListStyle(3, wide = true, tapped = false))
    }
}
