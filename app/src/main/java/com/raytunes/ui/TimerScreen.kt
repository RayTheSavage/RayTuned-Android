package com.raytunes.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.UiState
import com.raytunes.perf.DragTimer
import com.raytunes.perf.PerfSource
import com.raytunes.perf.PerfState
import com.raytunes.perf.RunResult
import com.raytunes.perf.SavedRun
import java.util.Locale

@Composable
fun TimerScreen(state: UiState, vm: MainViewModel) {
    val perf = vm.perf
    val ps by perf.state.collectAsState()
    val context = LocalContext.current
    var locationDenied by remember { mutableStateOf(false) }
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            locationDenied = false
            perf.start()
        } else {
            locationDenied = true
        }
    }
    fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (ps.source == PerfSource.Gps && !hasFineLocation()) {
            askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else {
            locationDenied = false
            perf.start()
        }
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
    ) {
        item {
            CockpitCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeader(title = "Speed source")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PerfSource.entries.forEach { s ->
                            FilterChip(
                                selected = ps.source == s,
                                onClick = {
                                    if (s == PerfSource.Gps && ps.active && !hasFineLocation()) {
                                        perf.stop()
                                        perf.setSource(PerfSource.Gps)
                                        askLocation.launch(
                                            arrayOf(
                                                Manifest.permission.ACCESS_FINE_LOCATION,
                                                Manifest.permission.ACCESS_COARSE_LOCATION,
                                            ),
                                        )
                                    } else {
                                        locationDenied = false
                                        perf.setSource(s)
                                    }
                                },
                                label = { Text(s.label) },
                            )
                        }
                    }
                    HorizontalDivider(color = RayColors.BorderSubtle)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("1-ft rollout", color = RayColors.TextPrimary, fontWeight = FontWeight.Medium)
                            Text(
                                "Drag strip style: the clock starts after the car has moved 1 ft.",
                                style = MaterialTheme.typography.bodySmall,
                                color = RayColors.TextSecondary,
                            )
                        }
                        Switch(checked = ps.rollout, onCheckedChange = { perf.setRollout(it) })
                    }
                }
            }
        }
        item { StatusCard(state, ps, locationDenied = locationDenied, onStart = ::start, onStop = { perf.stop() }) }
        ps.current?.let { r -> item { ResultCard("This run", r) } }
        item { ProgressCard(ps) }
        if (ps.history.isNotEmpty()) {
            item { SectionHeader(title = "Saved runs (${ps.history.size})") }
            items(ps.history, key = { it.file.name }) { run -> HistoryCard(run, onDelete = { perf.deleteRun(run) }) }
        }
        item {
            Text(
                "For closed courses and drag strips only. Timing is hands-free: set it up before you drive. " +
                    "Runs that reach 30 mph or 60 ft are saved automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.TextMuted,
            )
        }
    }
}

@Composable
private fun StatusCard(state: UiState, ps: PerfState, locationDenied: Boolean, onStart: () -> Unit, onStop: () -> Unit) {
    val activeBorder = when {
        !ps.active -> RayColors.Border
        ps.phase == DragTimer.Phase.Ready -> RayColors.Blue.copy(alpha = 0.6f)
        ps.phase == DragTimer.Phase.Running -> RayColors.Amber.copy(alpha = 0.65f)
        ps.phase == DragTimer.Phase.Done -> RayColors.Green.copy(alpha = 0.6f)
        else -> RayColors.Border
    }
    CockpitCard(Modifier.fillMaxWidth(), borderColor = activeBorder) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!ps.active) {
                SectionHeader(
                    title = "Drag timer",
                    trailing = { StatusPill("STANDBY", RayColors.TextMuted, RayColors.CardElevated) },
                )
                Text(
                    if (ps.source == PerfSource.Gps) {
                        "Uses the phone's GPS speed. No car connection needed. Works best with a clear view of the sky."
                    } else {
                        "Uses the car's speed over the cable or Bluetooth adapter. Updates faster than phone GPS, " +
                            "but it's wheel speed: wheelspin makes times look quicker than they are."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextSecondary,
                )
                Button(onClick = onStart) { Text("Start timer", fontWeight = FontWeight.Bold) }
            } else {
                val (title, detail, pillColor, pillBg) = when (ps.phase) {
                    DragTimer.Phase.WaitingForStop -> Quad("Come to a stop", "Timing arms when the car is stopped.", RayColors.TextSecondary, RayColors.CardElevated)
                    DragTimer.Phase.Ready -> Quad("Ready to launch", "Launch when you're ready. Timing starts on its own.", RayColors.Blue, RayColors.BlueDim)
                    DragTimer.Phase.Running -> Quad("Timing…", "Keep going. The run ends when you slow to a stop.", RayColors.Amber, RayColors.AmberDim)
                    DragTimer.Phase.Done -> Quad("Run finished", "Stop the car to arm the next run.", RayColors.Green, RayColors.GreenDim)
                }
                StatusPill(title.uppercase(), pillColor, pillBg, dot = true)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = RayColors.TextSecondary)
                Text(
                    ps.speedMph?.let { String.format(Locale.US, "%.1f mph", it) } ?: "-- mph",
                    style = TabularStyle.copy(fontSize = 48.sp, fontWeight = FontWeight.Bold),
                    color = RayColors.TextPrimary,
                )
                val quality = buildList {
                    add(String.format(Locale.US, "%.1f Hz", ps.rateHz))
                    ps.gpsSpeedAccuracyMph?.let { add(String.format(Locale.US, "±%.1f mph", it)) }
                    ps.satellites?.let { add("$it sats") }
                }.joinToString(" · ")
                Text(quality, style = TabularStyle.copy(fontSize = 11.sp), color = RayColors.TextMuted)
                when {
                    ps.source == PerfSource.Car && state.connection != ConnectionState.Connected ->
                        Warn("Not connected to the car. Connect on the Connect tab.")
                    ps.speedMph == null && ps.source == PerfSource.Gps ->
                        Warn("Waiting for GPS. This can take a minute outside.")
                    ps.rateHz in 0.1..4.0 ->
                        Warn("Under 5 readings a second: times are estimates (often within 0.1–0.2 s). A dedicated 10 Hz GPS receiver is more exact.")
                }
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(containerColor = RayColors.Red, contentColor = Color.White),
                ) { Text("Stop timer", fontWeight = FontWeight.Bold) }
            }
            if (locationDenied) {
                Warn("Location permission is required for Phone GPS timing. Allow Precise Location or switch to Car speed (OBD).")
            }
            ps.message?.let { Warn(it) }
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@Composable
private fun Warn(text: String) {
    Text(text, color = RayColors.Amber, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ResultCard(title: String, r: RunResult) {
    CockpitCard(Modifier.fillMaxWidth(), borderColor = RayColors.Blue.copy(alpha = 0.45f)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionHeader(title = title)
            ResultLines(r)
        }
    }
}

@Composable
private fun ResultLines(r: RunResult) {
    if (r.speedSplits.isEmpty() && r.distanceSplits.isEmpty()) {
        Text("No splits yet.", style = MaterialTheme.typography.bodySmall, color = RayColors.TextMuted)
    }
    r.speedSplits.forEach { Line(it.target.label, String.format(Locale.US, "%.2f s", it.seconds)) }
    r.distanceSplits.forEach {
        val v = if (it.target.showSpeed) String.format(Locale.US, "%.2f s @ %.1f mph", it.seconds, it.mph)
        else String.format(Locale.US, "%.2f s", it.seconds)
        Line(it.target.label, v)
    }
    Text(
        String.format(
            Locale.US, "Top %.1f mph · %.0f ft · %s%s",
            r.peakMph, r.distanceFt,
            if (r.avgIntervalMs > 0) String.format(Locale.US, "%.1f Hz", 1000.0 / r.avgIntervalMs) else "",
            if (r.rollout) " · 1-ft rollout" else "",
        ),
        style = TabularStyle.copy(fontSize = 11.sp),
        color = RayColors.TextMuted,
    )
    if (r.maxGapMs > 1500) Warn(String.format(Locale.US, "Signal dropped for %.1f s during this run; times may be off.", r.maxGapMs / 1000))
}

@Composable
private fun Line(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = RayColors.TextSecondary)
        Text(value, style = TabularStyle.copy(fontWeight = FontWeight.Bold), color = RayColors.TextPrimary)
    }
}

@Composable
private fun HistoryCard(run: SavedRun, onDelete: () -> Unit) {
    CockpitCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(run.whenText, style = TabularStyle.copy(fontWeight = FontWeight.Bold), color = RayColors.TextPrimary)
                    Text(run.source, style = MaterialTheme.typography.bodySmall, color = RayColors.TextMuted)
                }
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "Delete run", tint = RayColors.TextMuted) }
            }
            Column(Modifier.padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) { ResultLines(run.result) }
        }
    }
}
