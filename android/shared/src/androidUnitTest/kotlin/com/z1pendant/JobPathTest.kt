package com.z1pendant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** The toolpath from above (live job view) and the file's thumbnail trailer. */
class JobPathTest {
    private val eps = 1e-4f

    @Test fun movesKeepTheirLinesAndKind() {
        val p = JobPath.parse("""
            G21 G90
            G0 X0 Y0 Z5
            G1 Z-1 F300
            G1 X10
            Y20
            G0 Z5
            G0 X30 Y30
        """.trimIndent())!!
        // Z-only moves draw nothing; the rest in file order.
        assertEquals(3, p.size)
        assertArrayEquals(intArrayOf(4, 5, 7), p.line)
        assertEquals(listOf(true, true, false), p.feed.toList())
        // The box is the feed moves': the rapid out to 30,30 doesn't stretch it.
        assertEquals(0f, p.minX, eps); assertEquals(10f, p.maxX, eps); assertEquals(0f, p.minY, eps); assertEquals(20f, p.maxY, eps)
        assertFalse(p.rotary)
    }

    @Test fun doneCountFollowsTheMachinesLine() {
        val p = JobPath.parse("G1 X1 F100\nG1 X2\nG1 X3\nG1 X4\n")!!
        assertEquals(0, p.doneCount(0)); assertEquals(0, p.doneCount(1))
        assertEquals("on line 3: lines 1 and 2 are done", 2, p.doneCount(3))
        assertEquals(4, p.doneCount(99))
    }

    @Test fun relativeAndInches() {
        val p = JobPath.parse("G20 G91\nG1 X1 F10\nG1 Y1\n")!!
        assertEquals(25.4f, p.x1[0], eps); assertEquals(25.4f, p.y1[1], eps)
    }

    @Test fun machineMovesAreNotThePath() {
        val p = JobPath.parse("G53 G0 X-100 Y-100\nG10 L20 P0 X0 Y0\nG38.2 Z-10 F100\nG1 X5 Y0 F500\n")!!
        assertEquals(1, p.size)
        assertEquals(0f, p.x0[0], eps); assertEquals(5f, p.x1[0], eps)
    }

    @Test fun arcsAreDrawnRound() {
        // A full circle of radius 10 around (10, 0), counter-clockwise from (0, 0).
        val p = JobPath.parse("G17 G90\nG1 X0 Y0 F500\nG3 X0 Y0 I10 J0\n")!!
        assertTrue("several pieces, ${p.size}", p.size >= 30)
        for (i in 0 until p.size) assertEquals(10.0, hypot(p.x1[i] - 10.0, p.y1[i].toDouble()), 1e-3)
        assertEquals(0f, p.minX, 0.01f); assertEquals(20f, p.maxX, 0.01f); assertEquals(-10f, p.minY, 0.05f); assertEquals(10f, p.maxY, 0.05f)
        // Clockwise the other way round: through the bottom first.
        val cw = JobPath.parse("G1 X0 Y0 F500\nG2 X20 Y0 I10 J0\n")!!
        assertTrue(cw.y1[cw.size / 2] > 9f)
        val ccw = JobPath.parse("G1 X0 Y0 F500\nG3 X20 Y0 I10 J0\n")!!
        assertTrue(ccw.y1[ccw.size / 2] < -9f)
    }

    @Test fun radiusArcs() {
        // Short clockwise arc from (0,0) to (2,0), R √2: centre (1, −1), so it bulges up.
        val c = JobPath.arcCenter(0.0, 0.0, 2.0, 0.0, cw = true, i = null, j = null, r = kotlin.math.sqrt(2.0))!!
        assertEquals(1.0, c.first, 1e-9); assertEquals(-1.0, c.second, 1e-9)
        // R < 0 takes the long way: the centre on the other side.
        val l = JobPath.arcCenter(0.0, 0.0, 2.0, 0.0, cw = true, i = null, j = null, r = -kotlin.math.sqrt(2.0))!!
        assertEquals(1.0, l.second, 1e-9)
        assertNull("too small to reach", JobPath.arcCenter(0.0, 0.0, 10.0, 0.0, cw = true, i = null, j = null, r = 1.0))
    }

    @Test fun tinyMovesAreMerged() {
        // 20 000 moves of 0.005 mm along a 100 mm line: far finer than a screen shows.
        val g = buildString { append("G1 X0 Y0 F500\n"); for (i in 1..20_000) append("G1 X${i * 0.005}\n") }
        val p = JobPath.parse(g)!!
        assertTrue("merged to ${p.size}", p.size < 2_000)
        assertEquals(100f, p.x1[p.size - 1], 1e-3f)
        assertEquals("the last piece ends on the file's last line", 20_001, p.line[p.size - 1])
        assertEquals(100f, p.width, 1e-3f)
    }

    @Test fun rotaryIsNoted() {
        assertTrue(JobPath.parse("G1 X10 A90 F500\n")!!.rotary)
    }

    @Test fun nothingToDraw() {
        assertNull(JobPath.parse("G0 Z5\nG1 Z-1 F100\nM5\n"))
        assertNull(JobPath.parse(""))
    }

    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    @Test fun thumbnailTrailer() {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 0, 0, 13)
        val b64 = kotlin.io.encoding.Base64.encode(png)
        // Makera's form: one ';'-prefixed base64 line between the markers, at the end of the file.
        val g = "G1 X1 F100\nM30\n;(thumbnail_image_begin)\n;$b64\n;(thumbnail_image_end)\n"
        assertArrayEquals(png, jobThumbnail(g))
        // Split over several lines works too.
        val split = "M30\n;(thumbnail_image_begin)\n;${b64.substring(0, 8)}\n;${b64.substring(8)}\n;(thumbnail_image_end)\n"
        assertArrayEquals(png, jobThumbnail(split))
        assertNull("no trailer", jobThumbnail("G1 X1 F100\nM30\n"))
        assertNull("not a PNG", jobThumbnail(";(thumbnail_image_begin)\n;aGVsbG8gd29ybGQ=\n;(thumbnail_image_end)\n"))
        assertNull("no end marker", jobThumbnail(";(thumbnail_image_begin)\n;$b64\n"))
        // The parser carries both.
        val t = JobFileParser.parse(g)
        assertArrayEquals(png, t.thumbnail)
        assertEquals(1, t.path!!.size)
    }
}
