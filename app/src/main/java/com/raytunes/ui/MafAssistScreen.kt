package com.raytunes.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.raytunes.MainViewModel
import com.raytunes.UiState
import com.raytunes.logging.MafAssist
import java.io.File
import java.util.Locale

/** MAF scaling assistant: pick the ROM the car was running and logs driven on it, see corrections per MAF point. */
@Composable
fun MafAssistScreen(state: UiState, vm: MainViewModel, onClose: () -> Unit) {
    val m = state.mafAssist
    val showing = m.result != null || m.message != null || m.busy
    BackHandler { if (showing) vm.mafAssistClear() else onClose() }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("MAF scaling assistant", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { if (showing) vm.mafAssistClear() else onClose() }) { Text(if (showing) "Back" else "Close") }
        }
        when {
            m.busy -> Text("Working through ${m.logCount} log${if (m.logCount == 1) "" else "s"}…", modifier = Modifier.padding(top = 16.dp))
            m.message != null -> Text(m.message, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp))
            m.result != null -> Results(m, vm)
            else -> Picker(state, vm)
        }
    }
}

@Composable
private fun Picker(state: UiState, vm: MainViewModel) {
    val choices by androidx.compose.runtime.produceState<List<com.raytunes.RomChoice>?>(null) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.romChoices() }
    }
    val roms = choices.orEmpty()
    var rom by rememberSaveable { mutableStateOf<String?>(null) }
    // Pick the newest usable ROM once the list is in.
    androidx.compose.runtime.LaunchedEffect(choices) {
        if (rom == null) rom = choices?.firstOrNull { it.hasDefinition }?.file?.name
    }
    var picked by rememberSaveable { mutableStateOf(setOf<String>()) }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Text(
                "Drive normally with fuel trims, Mass Airflow, Wideband Lambda and Commanded Lambda logged " +
                    "(cruise, gentle acceleration, a few pulls, engine warm). RayTuned works out how far off each point " +
                    "of the MAF table is. Nothing is changed.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text("1. The ROM the car was running", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
            when {
                choices == null -> Text("Checking your ROM backups…", style = MaterialTheme.typography.bodySmall)
                roms.isEmpty() -> Text("No ROM backups yet. Back up the car's ROM first (Tune tab).", style = MaterialTheme.typography.bodySmall)
                roms.none { it.hasDefinition } -> Text(
                    "None of your backups has an imported definition yet. Import the definition for your ROM (Tune tab → ROM definitions).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
            }
        }
        items(roms, key = { "rom-${it.file.name}" }) { c ->
            val usable = c.hasDefinition
            Row(
                Modifier.fillMaxWidth().clickable(enabled = usable) { rom = c.file.name }
                    .then(if (usable) Modifier else Modifier.alpha(0.45f)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = rom == c.file.name, onClick = { rom = c.file.name }, enabled = usable)
                Column {
                    Text(c.file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(c.note, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Text("2. Logs driven on it", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
            if (state.logFiles.isEmpty()) Text("No logs yet (Logs tab).", style = MaterialTheme.typography.bodySmall)
        }
        items(state.logFiles, key = { "log-${it.name}" }) { f ->
            val on = f.name in picked
            Row(
                Modifier.fillMaxWidth().clickable { picked = if (on) picked - f.name else picked + f.name },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = on, onCheckedChange = { picked = if (it) picked + f.name else picked - f.name })
                Text(f.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        item {
            Button(
                onClick = {
                    val r = roms.first { it.file.name == rom }.file
                    vm.mafAssistRun(r, state.logFiles.filter { it.name in picked })
                },
                enabled = rom != null && picked.isNotEmpty(),
                modifier = Modifier.padding(vertical = 12.dp),
            ) { Text("Work out corrections") }
        }
    }
}

private fun pct(v: Double) = String.format(Locale.US, "%+.1f%%", v)
private fun num(v: Double) = String.format(Locale.US, if (v >= 100) "%.1f" else "%.2f", v)

private fun tint(p: Double?): Color = when {
    p == null -> Color.Transparent
    kotlin.math.abs(p) < 2 -> Color(0xFF3C8D5A)
    kotlin.math.abs(p) < 5 -> Color(0xFFB08A2E)
    else -> Color(0xFFB8452F)
}

@Composable
private fun Results(m: com.raytunes.MafAssistState, vm: MainViewModel) {
    val r = m.result!!
    var onlyData by rememberSaveable { mutableStateOf(true) }
    val rows = if (onlyData) r.points.filter { it.errorPct != null } else r.points

    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item {
            Text("${m.romName}  ·  ${m.logCount} log${if (m.logCount == 1) "" else "s"}", style = MaterialTheme.typography.labelMedium)
            Card(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                colors = CardDefaults.cardColors(containerColor = tint(r.averagePct).copy(alpha = 0.18f)),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (r.averagePct == null) {
                        Text("Not enough steady data", style = MaterialTheme.typography.titleMedium)
                        Text("Each MAF point needs about ${MafAssist.MIN_WEIGHT.toInt()} steady samples. Log longer drives.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("Overall: MAF reads ${pct(r.averagePct)} ${if (r.averagePct >= 0) "low" else "high"}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (kotlin.math.abs(r.averagePct) < 1.95) "Within 2%: the MAF scaling is good where you drove."
                            else if (kotlin.math.abs(r.averagePct) < 3.0) "Close: a small correction tidies it up."
                            else "Positive = the engine ran leaner than the ECU expected, so those points should read more airflow.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        m.intakeSuggestedPct?.let { s ->
                            Text(
                                (m.intakeNowPct?.let { "This ROM's intake correction is ${pct(it)}. " } ?: "") +
                                    "Suggested Aftermarket intake MAF correction: ${pct(s)} (one step, capped at ±${MafAssist.MAX_STEP_PCT.toInt()}%). " +
                                    "Set it with the Aftermarket intake preset.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    Text(
                        "Used ${r.usedClosed} cruise samples (fuel trims) and ${r.usedOpen} enrichment samples (wideband).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (r.missing.isNotEmpty()) {
                Text("Not in the logs: ${r.missing.joinToString("; ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (r.skipped.isNotEmpty()) {
                Text(
                    "Left out: " + r.skipped.entries.joinToString(", ") { (why, n) -> "$why ($n)" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                Text("Per MAF point", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text("Only points with data", style = MaterialTheme.typography.labelMedium)
                Switch(checked = onlyData, onCheckedChange = { onlyData = it }, modifier = Modifier.padding(start = 6.dp))
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                listOf("Volts" to 56, "g/s now" to 70, "Samples" to 62, "Error" to 66, "Suggested" to 80).forEach { (h, w) ->
                    Text(h, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(w.dp), textAlign = TextAlign.End)
                }
            }
            HorizontalDivider()
        }
        items(rows, key = { it.volts }) { p ->
            val dim = p.errorPct == null
            Row(
                Modifier.fillMaxWidth().background(tint(p.errorPct).copy(alpha = 0.16f)).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val style = MaterialTheme.typography.bodySmall
                val color = if (dim) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                Text(p.volts, style = style, color = color, modifier = Modifier.width(56.dp), textAlign = TextAlign.End)
                Text(num(p.gps), style = style, color = color, modifier = Modifier.width(70.dp), textAlign = TextAlign.End)
                Text(String.format(Locale.US, "%.0f", p.weight), style = style, color = color, modifier = Modifier.width(62.dp), textAlign = TextAlign.End)
                Text(p.errorPct?.let(::pct) ?: "–", style = style, color = color, modifier = Modifier.width(66.dp), textAlign = TextAlign.End)
                Text(p.suggestedGps?.let(::num) ?: "–", style = style, fontWeight = if (dim) FontWeight.Normal else FontWeight.SemiBold,
                    color = color, modifier = Modifier.width(80.dp), textAlign = TextAlign.End)
            }
        }
        item {
            Box(Modifier.height(8.dp))
            Text(
                "How to use it: change the MAF table a step at a time, drive and log again, and repeat until the errors are " +
                    "within about ±2%. The suggested values are capped at ±${MafAssist.MAX_STEP_PCT.toInt()}% per round on purpose. " +
                    "Points without enough data are left as they are.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        }
    }
}
