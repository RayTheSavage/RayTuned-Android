package com.raytunes.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.perf.MetricProgress
import com.raytunes.perf.PerfState
import com.raytunes.perf.RunProgress
import java.util.Locale

/**
 * Progress across saved runs for one metric (0-60, 1/4 mile...): a chart of every run's time
 * (quicker = higher), the best, the latest and how much has been gained since the first run.
 * Only runs timed the same way as the current settings are compared.
 */
@Composable
fun ProgressCard(ps: PerfState) {
    val source = ps.source.label
    val metrics = RunProgress.available(ps.history, source, ps.rollout)
    CockpitCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader(title = "Progress")
            val how = "$source, ${if (ps.rollout) "1-ft rollout" else "no rollout"}"
            if (metrics.isEmpty()) {
                Text(
                    "Your times show up here as you save runs, so you can see each change pay off. " +
                        "Comparing runs timed with: $how.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextSecondary,
                )
                return@Column
            }
            var chosen by rememberSaveable { mutableStateOf(metrics.first()) }
            if (chosen !in metrics) chosen = metrics.first()
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                metrics.forEach { m -> FilterChip(selected = m == chosen, onClick = { chosen = m }, label = { Text(m) }) }
            }
            val p = RunProgress.of(ps.history, chosen, source, ps.rollout) ?: return@Column
            Stats(p)
            if (p.points.size >= 2) Chart(p)
            Text(
                "Only runs timed with $how are compared. Change the source or rollout above to see the others.",
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.TextMuted,
            )
        }
    }
}

private fun s(v: Double) = String.format(Locale.US, "%.2f s", v)
private fun signed(v: Double) = String.format(Locale.US, "%+.2f s", -v) // negative = quicker

@Composable
private fun Stats(p: MetricProgress) {
    @Composable
    fun line(label: String, value: String, color: Color = RayColors.TextPrimary) {
        Row(Modifier.fillMaxWidth()) {
            Text(label, Modifier.weight(1f), color = RayColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
            Text(value, style = TabularStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = color)
        }
    }
    val trap = { t: Double? -> t?.let { String.format(Locale.US, " @ %.1f mph", it) } ?: "" }
    line("Best (${p.best.whenText.take(10)})", s(p.best.seconds) + trap(p.best.trapMph), RayColors.Blue)
    line("Latest", s(p.latest.seconds) + trap(p.latest.trapMph))
    p.lastChange?.let { line("Latest vs run before", signed(it), if (it >= 0) RayColors.Green else RayColors.Amber) }
    if (p.points.size >= 2) line("Gained since first run (${p.points.size} runs)", signed(p.gainedVsFirst), RayColors.Green)
}

@Composable
private fun Chart(p: MetricProgress) {
    val line = RayColors.TextSecondary
    val best = RayColors.Blue
    val grid = RayColors.Border
    val times = p.points.map { it.seconds }
    val lo = times.min()
    val hi = times.max()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Quicker ↑   fastest ${s(lo)}", style = TabularStyle.copy(fontSize = 11.sp), color = RayColors.TextMuted)
        Box(
            Modifier
                .fillMaxWidth()
                .background(RayColors.Bg, RoundedCornerShape(10.dp))
                .border(1.dp, RayColors.BorderSubtle, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Canvas(Modifier.fillMaxWidth().height(120.dp)) {
                val span = (hi - lo).takeIf { it > 1e-9 } ?: 1.0
                fun at(i: Int, t: Double) = Offset(
                    x = if (times.size == 1) size.width / 2 else i * size.width / (times.size - 1),
                    // Quicker (smaller time) is drawn higher; small margin top and bottom.
                    y = size.height * (0.08f + 0.84f * ((t - lo) / span).toFloat()),
                )
                drawLine(grid, Offset(0f, at(0, lo).y), Offset(size.width, at(0, lo).y), strokeWidth = 1.dp.toPx())
                val path = Path()
                times.forEachIndexed { i, t -> val o = at(i, t); if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y) }
                drawPath(path, line, style = Stroke(width = 2.dp.toPx()))
                val bestIndex = times.indexOf(lo)
                times.forEachIndexed { i, t ->
                    drawCircle(if (i == bestIndex) best else line, radius = (if (i == bestIndex) 6 else 4).dp.toPx(), center = at(i, t))
                }
            }
        }
        Text(
            "slowest ${s(hi)}   ·   ${p.first.whenText.take(10)} → ${p.latest.whenText.take(10)}",
            style = TabularStyle.copy(fontSize = 11.sp),
            color = RayColors.TextMuted,
        )
    }
}
