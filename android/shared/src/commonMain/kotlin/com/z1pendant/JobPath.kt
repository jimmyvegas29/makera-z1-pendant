package com.z1pendant

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A job's toolpath seen from above, for the live view while it runs: every move's X/Y in work
 * coordinates (the frame the machine's WPos reports), each tagged with its file line (1-based, the
 * line the machine's progress `|P:line,…|` counts), so the part already cut can be told from the
 * rest. Feed moves (G1/G2/G3) and rapids (G0) are kept apart; pure Z moves draw nothing.
 *
 * Arcs in the XY plane (G17) are drawn as short straight pieces; arcs in G18/G19 show as their
 * chord (seen from above they're a straight line anyway). Machine-coordinate moves (G53, G28, G30,
 * probing) aren't part of the toolpath and are skipped, as the time estimate skips them.
 *
 * Long finishing passes can have hundreds of thousands of tiny moves: pieces shorter than about
 * 1/1500 of the part's size are merged into the next, so the drawing stays quick and looks the same.
 */
class JobPath internal constructor(
    /** Segment i runs from (x0[i], y0[i]) to (x1[i], y1[i]). */
    val x0: FloatArray, val y0: FloatArray, val x1: FloatArray, val y1: FloatArray,
    /** The file line segment i ends on (non-decreasing). */
    val line: IntArray,
    /** Feed move (true) or rapid (false). */
    val feed: BooleanArray,
    /** The feed moves' box (all moves' if there are none). */
    val minX: Float, val minY: Float, val maxX: Float, val maxY: Float,
    /** The file moves a rotary axis (A or B): a top view shows only part of it. */
    val rotary: Boolean,
) {
    val size get() = line.size
    val width get() = maxX - minX
    val height get() = maxY - minY

    /** How many segments are done once the machine is on [currentLine]: those ending before it. */
    fun doneCount(currentLine: Long): Int {
        // First segment with line >= currentLine (binary search; lines are in file order).
        var lo = 0; var hi = size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (line[m] < currentLine) lo = m + 1 else hi = m }
        return lo
    }

    companion object {
        private val word = Regex("""([A-Za-z])\s*([-+]?(?:\d+\.?\d*|\.\d+))""")
        private val comment = Regex("""\([^)]*\)""")
        /** Arcs: at most this angle per straight piece. */
        private const val ARC_STEP = PI / 30
        /** Merge pieces shorter than the part's size over this. */
        private const val DETAIL = 1500f

        /** Null when the file has no X/Y moves to draw. */
        fun parse(text: String): JobPath? {
            val b = Builder()
            var x = 0.0; var y = 0.0
            var motion = 0; var plane = 17; var absolute = true; var inch = false
            var rotary = false
            var n = 0
            for (raw in text.lineSequence()) {
                n++
                val code = comment.replace(raw.substringBefore(';'), " ")
                if (code.isBlank()) continue
                val ws = word.findAll(code).map { it.groupValues[1].uppercase()[0] to it.groupValues[2].toDouble() }.toList()
                if (ws.isEmpty()) continue
                val gs = ws.filter { it.first == 'G' }.map { it.second }
                fun v(c: Char) = ws.lastOrNull { it.first == c }?.second
                for (g in gs) when {
                    g == 0.0 || g == 1.0 || g == 2.0 || g == 3.0 -> motion = g.toInt()
                    g == 17.0 || g == 18.0 || g == 19.0 -> plane = g.toInt()
                    g == 90.0 -> absolute = true
                    g == 91.0 -> absolute = false
                    g == 20.0 -> inch = true
                    g == 21.0 -> inch = false
                }
                if (ws.any { it.first == 'A' || it.first == 'B' }) rotary = true
                val machine = gs.any { it == 53.0 || it == 28.0 || it == 30.0 || it == 10.0 || it == 92.0 } || gs.any { abs(it - 38.0) < 1 }
                if (machine || ws.none { it.first == 'X' || it.first == 'Y' || it.first == 'Z' }) continue
                val s = if (inch) 25.4 else 1.0
                fun to(c: Char, cur: Double) = v(c)?.let { if (absolute) it * s else cur + it * s } ?: cur
                val nx = to('X', x); val ny = to('Y', y)
                val center = if (motion == 2 || motion == 3) arcCenter(x, y, nx, ny, motion == 2, v('I')?.times(s), v('J')?.times(s), v('R')?.times(s)) else null
                // A straight move, an arc in another plane (its chord from above), or one without a usable centre.
                if (center == null || plane != 17) b.move(x, y, nx, ny, motion != 0, n)
                else {
                    val (cx, cy) = center
                    val r = hypot(x - cx, y - cy)
                    val a0 = atan2(y - cy, x - cx); val a1 = atan2(ny - cy, nx - cx)
                    var sweep = if (motion == 2) a0 - a1 else a1 - a0
                    while (sweep <= 1e-9) sweep += 2 * PI
                    val pieces = max(1, ceil(sweep / ARC_STEP).toInt())
                    var px = x; var py = y
                    for (k in 1..pieces) {
                        val a = a0 + (if (motion == 2) -1 else 1) * sweep * k / pieces
                        val qx = if (k == pieces) nx else cx + r * cos(a)
                        val qy = if (k == pieces) ny else cy + r * sin(a)
                        b.move(px, py, qx, qy, true, n); px = qx; py = qy
                    }
                }
                x = nx; y = ny
            }
            return b.build(rotary)
        }

        /** The arc's centre from I/J (offsets from the start) or R (negative = the long way round). */
        internal fun arcCenter(x0: Double, y0: Double, x1: Double, y1: Double, cw: Boolean, i: Double?, j: Double?, r: Double?): Pair<Double, Double>? {
            if (i != null || j != null) return (x0 + (i ?: 0.0)) to (y0 + (j ?: 0.0))
            if (r == null) return null
            val dx = x1 - x0; val dy = y1 - y0
            val d = hypot(dx, dy)
            if (d < 1e-9 || d > 2 * abs(r) + 1e-6) return null
            val h = sqrt(max(0.0, r * r - d * d / 4))
            // Centre to the right of the chord for a short CW arc (left for CCW); R < 0 flips it.
            val side = (if (cw) 1 else -1) * (if (r < 0) -1 else 1)
            val mx = (x0 + x1) / 2; val my = (y0 + y1) / 2
            return (mx + side * h * dy / d) to (my - side * h * dx / d)
        }
    }

    /** Collects moves, merging runs of tiny pieces (decided once the part's size is known). */
    private class Builder {
        var x0 = FloatArray(1024); var y0 = FloatArray(1024); var x1 = FloatArray(1024); var y1 = FloatArray(1024)
        var ln = IntArray(1024); var fd = BooleanArray(1024)
        var n = 0
        var fMinX = Float.MAX_VALUE; var fMinY = Float.MAX_VALUE; var fMaxX = -Float.MAX_VALUE; var fMaxY = -Float.MAX_VALUE
        var aMinX = Float.MAX_VALUE; var aMinY = Float.MAX_VALUE; var aMaxX = -Float.MAX_VALUE; var aMaxY = -Float.MAX_VALUE

        fun move(ax: Double, ay: Double, bx: Double, by: Double, feed: Boolean, line: Int) {
            if (ax == bx && ay == by) return                    // Z only: nothing to see from above
            if (n == ln.size) grow()
            x0[n] = ax.toFloat(); y0[n] = ay.toFloat(); x1[n] = bx.toFloat(); y1[n] = by.toFloat(); ln[n] = line; fd[n] = feed
            n++
            val lx = min(ax, bx).toFloat(); val hx = max(ax, bx).toFloat(); val ly = min(ay, by).toFloat(); val hy = max(ay, by).toFloat()
            aMinX = min(aMinX, lx); aMaxX = max(aMaxX, hx); aMinY = min(aMinY, ly); aMaxY = max(aMaxY, hy)
            if (feed) { fMinX = min(fMinX, lx); fMaxX = max(fMaxX, hx); fMinY = min(fMinY, ly); fMaxY = max(fMaxY, hy) }
        }

        private fun grow() {
            val c = ln.size * 2
            x0 = x0.copyOf(c); y0 = y0.copyOf(c); x1 = x1.copyOf(c); y1 = y1.copyOf(c); ln = ln.copyOf(c); fd = fd.copyOf(c)
        }

        fun build(rotary: Boolean): JobPath? {
            if (n == 0) return null
            val hasFeed = fMinX <= fMaxX
            val minX = if (hasFeed) fMinX else aMinX; val maxX = if (hasFeed) fMaxX else aMaxX
            val minY = if (hasFeed) fMinY else aMinY; val maxY = if (hasFeed) fMaxY else aMaxY
            val tol = max(maxX - minX, maxY - minY) / DETAIL
            // Merge: a piece of the same kind that starts where the last kept one ends, while the kept
            // one is still shorter than tol, is folded into it (its end and line move on).
            var k = 0
            for (i in 0 until n) {
                if (k > 0 && fd[k - 1] == fd[i] && x1[k - 1] == x0[i] && y1[k - 1] == y0[i] &&
                    hypot((x1[k - 1] - x0[k - 1]).toDouble(), (y1[k - 1] - y0[k - 1]).toDouble()) < tol) {
                    x1[k - 1] = x1[i]; y1[k - 1] = y1[i]; ln[k - 1] = ln[i]
                } else {
                    x0[k] = x0[i]; y0[k] = y0[i]; x1[k] = x1[i]; y1[k] = y1[i]; ln[k] = ln[i]; fd[k] = fd[i]; k++
                }
            }
            return JobPath(x0.copyOf(k), y0.copyOf(k), x1.copyOf(k), y1.copyOf(k), ln.copyOf(k), fd.copyOf(k), minX, minY, maxX, maxY, rotary)
        }
    }
}

/**
 * The picture Makera's software (and some CAM scripts) put at the end of a job file, for the job
 * list: `;(thumbnail_image_begin)`, the base64 PNG on `;`-prefixed lines, `;(thumbnail_image_end)`.
 * Returns the PNG's bytes, or null when the file has none (or it doesn't decode).
 */
@OptIn(ExperimentalEncodingApi::class)
fun jobThumbnail(text: String): ByteArray? {
    val begin = text.indexOf("(thumbnail_image_begin)").takeIf { it >= 0 } ?: return null
    val end = text.indexOf("(thumbnail_image_end)", begin).takeIf { it >= 0 } ?: return null
    val b64 = text.substring(text.indexOf('\n', begin).takeIf { it in 0 until end } ?: return null, end)
        .lineSequence().map { it.trim().removePrefix(";").trim() }.filter { it.isNotEmpty() && !it.startsWith("(") }.joinToString("")
    if (b64.isEmpty()) return null
    val png = runCatching { Base64.Mime.decode(b64) }.getOrNull() ?: return null
    // PNG signature: \x89 P N G
    return png.takeIf { it.size > 8 && it[0] == 0x89.toByte() && it[1] == 'P'.code.toByte() && it[2] == 'N'.code.toByte() && it[3] == 'G'.code.toByte() }
}
