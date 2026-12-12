package com.z1pendant

import androidx.compose.ui.unit.dp
import com.z1pendant.ui.PictureLayout
import com.z1pendant.ui.pictureLayout
import org.junit.Assert.assertEquals
import org.junit.Test

/** How the temperature graph and the toolpath share the job page's last space. */
class PictureLayoutTest {
    @Test fun noPictureLeavesTheGraphAlone() = assertEquals(PictureLayout.NONE, pictureLayout(false, 500.dp))

    @Test fun roomyShowsBoth() = assertEquals(PictureLayout.BOTH, pictureLayout(true, 400.dp))

    /** The Galaxy Z Fold's inner screen held sideways: about 260 dp. */
    @Test fun aLittleShortLowersTheGraph() = assertEquals(PictureLayout.BOTH_COMPACT, pictureLayout(true, 260.dp))

    /** The Fold's cover screen, a phone: the toolpath opens in the graph's place. */
    @Test fun shortMakesASection() = assertEquals(PictureLayout.SECTION, pictureLayout(true, 150.dp))
}
