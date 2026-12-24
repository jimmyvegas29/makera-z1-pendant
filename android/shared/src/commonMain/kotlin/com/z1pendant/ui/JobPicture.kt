package com.z1pendant.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.z1pendant.JobPath
import com.z1pendant.JobTools
import com.z1pendant.link.MachineStatus
import com.z1pendant.platform.decodeImage
import com.z1pendant.util.Fmt

/**
 * The job seen from above, in the space under the job's details: the toolpath with the part already
 * cut in bright blue, what's left dimmed, rapids dashed, and a dot where the tool is now (the
 * machine's WPos, the same frame as the file). Or the file's own picture (its thumbnail), when it
 * has one; with both, a tap on the label switches. Nothing when the file has neither, or when
 * there isn't room for it to be worth showing.
 */
@Composable
fun JobPicture(tools: JobTools?, st: MachineStatus?, line: Long, modifier: Modifier = Modifier) {
    val path = tools?.path
    val thumb = remember(tools) { tools?.thumbnail?.let(::decodeImage) }
    if (path == null && thumb == null) return
    var showPicture by remember(tools) { mutableStateOf(path == null) }
    val cs = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (maxHeight < 96.dp) return@BoxWithConstraints
        val roomy = maxHeight >= 200.dp
        Column(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(cs.secondaryContainer).padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (path != null) ViewTab("Toolpath", !showPicture, enabled = thumb != null) { showPicture = false }
                if (thumb != null) ViewTab("Picture", showPicture, enabled = path != null) { showPicture = true }
                Spacer(Modifier.weight(1f))
                if (path != null) Text("${mm(path.width)} × ${mm(path.height)} mm", fontSize = 11.5.sp, color = cs.onSurfaceVariant)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (showPicture && thumb != null) Image(thumb, "The job's picture", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                else if (path != null) ToolpathCanvas(path, line, st?.wpos?.let { if (it.size >= 2) Offset(it[0].toFloat(), it[1].toFloat()) else null },
                    Modifier.fillMaxSize())
            }
            // Short of room (a phone's job page): the picture before the position line.
            if (!showPicture && path != null && (path.rotary || roomy)) Row(verticalAlignment = Alignment.CenterVertically) {
                if (path.rotary) Text("Rotary job: seen from above", fontSize = 11.5.sp, color = Color(0xFFF59E0B))
                Spacer(Modifier.weight(1f))
                if (roomy) st?.wpos?.let { w ->
                    Text(listOf("X", "Y", "Z").mapIndexedNotNull { i, a -> w.getOrNull(i)?.let { "$a ${Fmt.fixed(it, 2)}" } }.joinToString("   "),
                        fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

private fun mm(v: Float) = if (v >= 100) "${kotlin.math.round(v).toInt()}" else Fmt.fixed(v.toDouble(), 1)

@Composable
private fun ViewTab(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Text(label, fontSize = 12.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        color = if (selected) cs.primary else cs.onSurfaceVariant,
        modifier = Modifier.clip(RoundedCornerShape(6.dp))
            .then(if (selected && enabled) Modifier.background(cs.primary.copy(alpha = 0.14f)) else Modifier)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = if (enabled) 8.dp else 0.dp, vertical = 3.dp))
}

/** The toolpath in pieces of [CHUNK] segments, each drawn whole (done or not) except the one the machine is in. */
private class PathChunks(val path: JobPath) {
    val starts = (0 until path.size step CHUNK).toList()
    val feed = starts.map { a -> Path().also { p -> for (i in a until minOf(a + CHUNK, path.size)) if (path.feed[i]) seg(p, i) } }
    val rapid = Path().also { p -> for (i in 0 until path.size) if (!path.feed[i]) seg(p, i) }
    private fun seg(p: Path, i: Int) { p.moveTo(path.x0[i], path.y0[i]); p.lineTo(path.x1[i], path.y1[i]) }
    companion object { const val CHUNK = 2000 }
}

@Composable
private fun ToolpathCanvas(path: JobPath, line: Long, tool: Offset?, modifier: Modifier) {
    val chunks = remember(path) { PathChunks(path) }
    val done = path.doneCount(line)
    val cs = MaterialTheme.colorScheme
    val doneColor = cs.primary
    val leftColor = cs.onSurfaceVariant.copy(alpha = 0.45f)
    val rapidColor = cs.onSurfaceVariant.copy(alpha = 0.35f)
    Canvas(modifier) {
        val m = 10.dp.toPx()
        val w = path.width.coerceAtLeast(1e-3f); val h = path.height.coerceAtLeast(1e-3f)
        val s = minOf((size.width - 2 * m) / w, (size.height - 2 * m) / h).coerceAtLeast(1e-6f)
        // Centred; Y up, as on the machine (back of the bed at the top).
        val left = (size.width - w * s) / 2; val top = (size.height - h * s) / 2
        withTransform({
            translate(left - path.minX * s, top + path.maxY * s)
            scale(s, -s, pivot = Offset.Zero)
        }) {
            val px = 1f / s
            drawPath(chunks.rapid, rapidColor, style = Stroke(1.dp.toPx() * px, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx() * px, 4.dp.toPx() * px))))
            val stroke = Stroke(1.5.dp.toPx() * px, cap = StrokeCap.Round)
            chunks.starts.forEachIndexed { k, a ->
                val b = minOf(a + PathChunks.CHUNK, path.size)
                when {
                    b <= done -> drawPath(chunks.feed[k], doneColor, style = stroke)
                    a >= done -> drawPath(chunks.feed[k], leftColor, style = stroke)
                    else -> {
                        drawPath(chunks.feed[k], leftColor, style = stroke)
                        for (i in a until done) if (path.feed[i])
                            drawLine(doneColor, Offset(path.x0[i], path.y0[i]), Offset(path.x1[i], path.y1[i]), stroke.width, StrokeCap.Round)
                    }
                }
            }
            // Work zero: a small cross, where it falls inside the view.
            val c = 6.dp.toPx() * px
            drawLine(Color(0xFF94A3B8), Offset(-c, 0f), Offset(c, 0f), px)
            drawLine(Color(0xFF94A3B8), Offset(0f, -c), Offset(0f, c), px)
            tool?.let { t ->
                drawCircle(Color.White, 6.dp.toPx() * px, t)
                drawCircle(Color(0xFFFACC15), 4.5.dp.toPx() * px, t)
            }
        }
    }
}
