package com.raytunes.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.logging.LogColumn
import com.raytunes.logging.LogData
import com.raytunes.logging.LogReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val MAX_PANELS = 5
private val PREFERRED = listOf(
    "Engine Speed",
    "Manifold Relative Pressure",
    "Manifold Pressure",
    "Boost",
    "A/F Sensor Lambda",
    "Closed Loop Lambda",
    "Lambda (Wideband)",
    "Air/Fuel Ratio",
    "Feedback Knock Correction",
)

/** A saved log as stacked charts: one value per panel, all sharing the same time axis. */
@Composable
fun LogChartScreen(file: File, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val loaded by produceState<Result<LogData>?>(null, file) {
        value = withContext(Dispatchers.IO) { runCatching { LogReader.read(file) } }
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            Text(file.nameWithoutExtension, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        val result = loaded
        when {
            result == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            result.isFailure -> Text("Couldn't read this log: ${result.exceptionOrNull()?.message}", Modifier.padding(16.dp))
            result.getOrNull()!!.rows < 2 -> Text("This log has no samples yet.", Modifier.padding(16.dp))
            else -> LogChart(result.getOrNull()!!)
        }
    }
}

@Composable
private fun LogChart(data: LogData) {
    var selected by remember(data) {
        val pref = PREFERRED.mapNotNull { n -> data.columns.indexOfFirst { it.name == n }.takeIf { it >= 0 } }
        mutableStateOf((pref.ifEmpty { data.columns.indices.take(3).toList() }).take(3))
    }
    val t0 = data.timeMs.first()
    val t1 = data.timeMs.last()
    var viewStart by remember(data) { mutableStateOf(t0) }
    var viewEnd by remember(data) { mutableStateOf(t1) }
    var cursorMs by remember(data) { mutableStateOf<Double?>(null) }

    // Value picker: one chip per logged value.
    LazyRow(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(data.columns.indices.toList()) { i ->
            val on = i in selected
            FilterChip(
                selected = on,
                onClick = {
                    selected = when {
                        on -> selected - i
                        selected.size >= MAX_PANELS -> selected.drop(1) + i
                        else -> selected + i
                    }
                },
                label = { Text(data.columns[i].name) },
            )
        }
    }

    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        val c = cursorMs
        Text(
            if (c != null) "At ${secs(c - t0)}" else "${data.rows} samples · ${secs(t1 - t0)} · drag to read values, pinch to zoom",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (viewStart > t0 || viewEnd < t1 || c != null) {
            TextButton(onClick = { viewStart = t0; viewEnd = t1; cursorMs = null }) { Text("Reset") }
        }
    }

    if (selected.isEmpty()) {
        Text("Pick one or more values above.", Modifier.padding(16.dp))
        return
    }

    // Panels share the gestures: one finger moves the read-out line, two fingers zoom and pan.
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 8.dp)
            .pointerInput(data) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun toMs(x: Float): Double {
                        if (size.width <= 0) return viewStart
                        return viewStart + (x / size.width).coerceIn(0f, 1f) * (viewEnd - viewStart)
                    }
                    cursorMs = toMs(down.position.x)
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            val totalSpan = (t1 - t0).coerceAtLeast(1.0)
                            val span = viewEnd - viewStart
                            if (size.width > 0 && span > 0.0) {
                                val zoom = event.calculateZoom().coerceIn(0.5f, 2f)
                                val pan = event.calculatePan().x
                                val centerMs = toMs(event.calculateCentroid().x)
                                val minSpan = min(totalSpan, max(200.0, totalSpan / 2000.0))
                                val newSpan = (span / zoom).coerceIn(minSpan, totalSpan)
                                val maxStart = (t1 - newSpan).coerceAtLeast(t0)
                                var s = centerMs - (centerMs - viewStart) * newSpan / span - pan / size.width * newSpan
                                s = s.coerceIn(t0, maxStart)
                                viewStart = s
                                viewEnd = s + newSpan
                            }
                            event.changes.forEach { it.consume() }
                        } else if (pressed.size == 1) {
                            cursorMs = toMs(pressed[0].position.x)
                            pressed[0].consume()
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        selected.forEach { i ->
            Panel(data, data.columns[i], viewStart, viewEnd, cursorMs, Modifier.weight(1f))
        }
        TimeAxis(viewStart - t0, viewEnd - t0)
    }
}

@Composable
private fun Panel(data: LogData, col: LogColumn, start: Double, end: Double, cursorMs: Double?, modifier: Modifier) {
    val dark = isSystemInDarkTheme()
    val line = if (dark) Color(0xFF3987E5) else Color(0xFF2A78D6) // one series per panel: one hue
    val surface = MaterialTheme.colorScheme.surface
    val grid = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val ink = MaterialTheme.colorScheme.onSurface
    val measurer = rememberTextMeasurer()

    val cursorIdx = cursorMs?.let { data.indexAt(it) }
    val cursorValue = cursorIdx?.let { col.values[it] }
    val decimals = decimalsFor(col)

    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(col.name, style = MaterialTheme.typography.labelLarge, color = ink, modifier = Modifier.weight(1f))
            Text(
                if (cursorValue != null && !cursorValue.isNaN()) "${fmt(cursorValue, decimals)} ${col.unit}"
                else "min ${fmt(col.min, decimals)} · max ${fmt(col.max, decimals)} ${col.unit}",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (cursorValue != null) FontWeight.SemiBold else FontWeight.Normal,
                color = if (cursorValue != null) ink else muted,
            )
        }
        Canvas(Modifier.fillMaxWidth().weight(1f)) {
            if (end <= start || size.width <= 0f || size.height <= 0f) return@Canvas
            // Y range from the visible samples, padded so the line doesn't touch the edges.
            val i0 = max(0, data.indexAt(start) - 1)
            val i1 = min(data.rows - 1, data.indexAt(end) + 1)
            var lo = Double.POSITIVE_INFINITY
            var hi = Double.NEGATIVE_INFINITY
            for (k in i0..i1) {
                val v = col.values[k]
                if (!v.isNaN()) { lo = min(lo, v); hi = max(hi, v) }
            }
            if (lo > hi) return@Canvas
            if (hi - lo < 1e-9) { lo -= 1.0; hi += 1.0 }
            val pad = (hi - lo) * 0.08
            lo -= pad; hi += pad

            fun x(ms: Double) = ((ms - start) / (end - start) * size.width).toFloat()
            fun y(v: Double) = (size.height - (v - lo) / (hi - lo) * size.height).toFloat()

            // Recessive grid: three lines, labelled at the left.
            val labelStyle = TextStyle(fontSize = 10.sp, color = muted)
            for (g in 0..2) {
                val v = lo + pad + (hi - lo - 2 * pad) * g / 2.0
                val gy = y(v)
                drawLine(grid, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
                drawText(measurer, fmt(v, decimals), topLeft = Offset(2f, (gy - 14.dp.toPx()).coerceAtLeast(0f)), style = labelStyle)
            }
            // A zero line where it matters (boost, knock, trims).
            if (lo < 0 && hi > 0) {
                drawLine(muted.copy(alpha = 0.6f), Offset(0f, y(0.0)), Offset(size.width, y(0.0)), strokeWidth = 1f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
            }

            drawSeries(data, col, i0, i1, ::x, ::y, line)

            if (cursorMs != null && cursorIdx != null) {
                val cx = x(data.timeMs[cursorIdx])
                drawLine(ink.copy(alpha = 0.55f), Offset(cx, 0f), Offset(cx, size.height), strokeWidth = 1.5f)
                val v = col.values[cursorIdx]
                if (!v.isNaN()) {
                    val c = Offset(cx, y(v))
                    drawCircle(surface, radius = 6.dp.toPx(), center = c)       // 2px surface ring
                    drawCircle(line, radius = 4.dp.toPx(), center = c)
                }
            }
        }
    }
}

/** Draws the line; when there are more samples than pixels, keeps each pixel's min and max so spikes aren't lost. */
private fun DrawScope.drawSeries(
    data: LogData, col: LogColumn, i0: Int, i1: Int,
    x: (Double) -> Float, y: (Double) -> Float, color: Color,
) {
    val path = Path()
    var started = false
    fun point(px: Float, py: Float) {
        if (!started) { path.moveTo(px, py); started = true } else path.lineTo(px, py)
    }
    val count = i1 - i0 + 1
    val buckets = max(1, size.width.toInt())
    if (count <= buckets * 2) {
        for (k in i0..i1) {
            val v = col.values[k]
            if (v.isNaN()) { started = false; continue }
            point(x(data.timeMs[k]), y(v))
        }
    } else {
        val per = count.toDouble() / buckets
        for (b in 0 until buckets) {
            val a = i0 + (b * per).toInt()
            val z = min(i1, i0 + ((b + 1) * per).toInt() - 1)
            var lo = Double.NaN; var hi = Double.NaN; var loK = a; var hiK = a
            for (k in a..z) {
                val v = col.values[k]
                if (v.isNaN()) continue
                if (lo.isNaN() || v < lo) { lo = v; loK = k }
                if (hi.isNaN() || v > hi) { hi = v; hiK = k }
            }
            if (lo.isNaN()) continue
            val px = b.toFloat()
            if (loK <= hiK) { point(px, y(lo)); point(px, y(hi)) } else { point(px, y(hi)); point(px, y(lo)) }
        }
    }
    drawPath(path, color, style = Stroke(width = 2.dp.toPx()))
}

@Composable
private fun TimeAxis(fromMs: Double, toMs: Double) {
    Row(Modifier.fillMaxWidth().height(20.dp)) {
        val steps = 4
        for (s in 0..steps) {
            Text(
                secs(fromMs + (toMs - fromMs) * s / steps),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                textAlign = when (s) {
                    0 -> androidx.compose.ui.text.style.TextAlign.Start
                    steps -> androidx.compose.ui.text.style.TextAlign.End
                    else -> androidx.compose.ui.text.style.TextAlign.Center
                },
            )
        }
    }
}

private fun secs(ms: Double): String =
    if (abs(ms) >= 60_000) String.format(Locale.US, "%d:%04.1f", (ms / 60_000).toInt(), (ms % 60_000) / 1000.0)
    else String.format(Locale.US, "%.2f s", ms / 1000.0)

private fun fmt(v: Double, decimals: Int): String =
    if (v.isNaN()) "--" else String.format(Locale.US, "%.${decimals}f", v)

private fun decimalsFor(col: LogColumn): Int {
    val range = col.max - col.min
    return when {
        range.isNaN() -> 1
        range >= 500 -> 0
        range >= 20 -> 1
        range >= 2 -> 2
        else -> 3
    }
}
