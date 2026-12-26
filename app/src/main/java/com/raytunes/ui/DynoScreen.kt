package com.raytunes.ui

import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.UiState
import com.raytunes.perf.DynoConfig
import com.raytunes.perf.DynoPoint
import com.raytunes.perf.DynoPresets
import com.raytunes.perf.DynoResult
import com.raytunes.perf.DynoState
import com.raytunes.perf.LivePullDetector
import com.raytunes.perf.SavedDynoPull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val WhpColor = RayColors.Blue
private val WtqColor = RayColors.Amber
private val BoostColor = RayColors.Green
private val GainColor = RayColors.Green
private val LossColor = RayColors.Red

@Composable
fun DynoScreen(state: UiState, vm: MainViewModel) {
    val dyno = vm.dyno
    val ds by dyno.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showSetup by rememberSaveable { mutableStateOf(false) }
    var showLogPicker by remember { mutableStateOf(false) }
    var renamingPull by remember { mutableStateOf<SavedDynoPull?>(null) }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
    ) {
        item {
            ArmAndSetupCard(
                state = state,
                ds = ds,
                showSetup = showSetup,
                onToggleSetup = { showSetup = !showSetup },
                onUpdateConfig = { dyno.updateConfig(it) },
                onArm = { dyno.arm() },
                onDisarm = { dyno.disarm() },
                onPickLog = {
                    vm.refreshLogs()
                    showLogPicker = true
                },
            )
        }

        ds.current?.let { current ->
            item {
                val compare = ds.comparePull?.takeIf { it.result != current }
                HeroDynoCard(
                    title = ds.currentLabel ?: "Latest pull",
                    result = current,
                    compare = compare,
                    onClearCompare = { compare?.let { dyno.toggleCompare(it) } },
                    onShare = { shareDynoSlip(context, ds.currentLabel ?: "Latest pull", current, compare) },
                )
            }
        }

        if (ds.history.isNotEmpty()) {
            item {
                SectionHeader(
                    title = "Saved pulls (${ds.history.size})",
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            items(ds.history, key = { it.file.name }) { pull ->
                val isSelected = ds.current == pull.result && ds.currentLabel == pull.label
                val isComparing = ds.compareId == pull.file.name
                DynoHistoryCard(
                    pull = pull,
                    selected = isSelected,
                    comparing = isComparing,
                    onSelect = { dyno.selectPull(pull) },
                    onToggleCompare = { dyno.toggleCompare(pull) },
                    onRename = { renamingPull = pull },
                    onDelete = { dyno.deletePull(pull) },
                )
            }
        }

        item {
            Text(
                "For closed courses and private roads only. Pull capture is hands-free: arm before you drive. " +
                    "Virtual Dyno estimates wheel power from RPM acceleration — use flat, level pavement in the same gear for repeatable comparisons.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 16.dp),
            )
        }
    }

    if (showLogPicker) {
        LogImportDialog(
            files = state.logFiles,
            onDismiss = { showLogPicker = false },
            onPick = { file ->
                showLogPicker = false
                scope.launch {
                    withContext(Dispatchers.IO) { dyno.importFromCsvFile(file) }
                }
            },
        )
    }

    renamingPull?.let { pull ->
        RenamePullDialog(
            initial = pull.label,
            onDismiss = { renamingPull = null },
            onSave = { label ->
                renamingPull = null
                dyno.renamePull(pull, label)
            },
        )
    }
}

@Composable
private fun ArmAndSetupCard(
    state: UiState,
    ds: DynoState,
    showSetup: Boolean,
    onToggleSetup: () -> Unit,
    onUpdateConfig: ((DynoConfig) -> DynoConfig) -> Unit,
    onArm: () -> Unit,
    onDisarm: () -> Unit,
    onPickLog: () -> Unit,
) {
    val cfg = ds.config
    val gearText = gearOrdinal(cfg.gear)
    val cardBorder = when {
        !ds.armed -> RayColors.Border
        ds.phase == LivePullDetector.Phase.Pulling -> WtqColor.copy(alpha = 0.65f)
        ds.phase == LivePullDetector.Phase.Done -> GainColor.copy(alpha = 0.6f)
        else -> WhpColor.copy(alpha = 0.6f)
    }

    CockpitCard(Modifier.fillMaxWidth(), borderColor = cardBorder) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(cfg.preset.label, style = MaterialTheme.typography.titleMedium)
                    Text(
                        String.format(
                            Locale.US,
                            "%s gear · %,.0f lbs · %s",
                            gearText,
                            cfg.totalWeightLbs,
                            if (cfg.saeCorrection) "SAE on" else "Uncorrected",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onToggleSetup, enabled = !ds.armed) {
                    Text("Car setup")
                    Icon(
                        if (showSetup) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = null,
                    )
                }
            }

            if (showSetup && !ds.armed) {
                HorizontalDivider()
                CarSetupPanel(cfg = cfg, onUpdateConfig = onUpdateConfig)
                HorizontalDivider()
            }

            if (ds.armed) {
                val (phaseTitle, phaseColor, phaseBg) = when (ds.phase) {
                    LivePullDetector.Phase.Pulling -> Triple("PULLING! KEEP FOOT DOWN…", WtqColor, RayColors.AmberDim)
                    LivePullDetector.Phase.Done -> Triple("PULL SAVED!", GainColor, RayColors.GreenDim)
                    else -> Triple("ARMED — GO WOT IN ${gearText.uppercase()} GEAR", WhpColor, RayColors.BlueDim)
                }
                StatusPill(phaseTitle, phaseColor, phaseBg, dot = true)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    LiveStat(
                        label = "RPM",
                        value = ds.liveRpm?.let { String.format(Locale.US, "%,.0f", it) } ?: "--",
                        accent = WhpColor,
                        modifier = Modifier.weight(1f),
                    )
                    LiveStat(
                        label = "TPS",
                        value = ds.liveThrottlePct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--",
                        accent = WtqColor,
                        modifier = Modifier.weight(1f),
                    )
                    LiveStat(
                        label = "BOOST",
                        value = ds.liveBoostPsi?.let { String.format(Locale.US, "%.1f psi", it) } ?: "--",
                        accent = BoostColor,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    String.format(Locale.US, "%.1f Hz live telemetry", ds.rateHz),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.connection != ConnectionState.Connected) {
                    Text(
                        "Not connected to the car. Connect on the Connect tab to capture live pulls.",
                        color = MaterialTheme.colorScheme.secondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else {
                Text(
                    "Arm before a single-gear WOT pull (~2,500–6,500 RPM in $gearText gear). " +
                        "Auto-starts at ≥80% throttle and saves when you lift, or dyno any saved log CSV.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.connection != ConnectionState.Connected) {
                    Text(
                        "Not connected to the car — you can still import a saved log CSV below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (ds.armed) {
                    Button(
                        onClick = onDisarm,
                        colors = ButtonDefaults.buttonColors(containerColor = RayColors.Red, contentColor = Color.White),
                        modifier = Modifier.weight(1f),
                    ) { Text("Disarm", fontWeight = FontWeight.Bold) }
                } else {
                    Button(
                        onClick = onArm,
                        modifier = Modifier.weight(1f),
                    ) { Text("Arm $gearText-Gear Pull", fontWeight = FontWeight.Bold) }
                }
                OutlinedButton(
                    onClick = onPickLog,
                    enabled = !ds.armed,
                ) { Text("From Saved Log") }
            }

            ds.message?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }
    }
}

@Composable
private fun LiveStat(label: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = RayColors.TextMuted)
        Text(
            value,
            style = TabularStyle.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold),
            color = accent,
            maxLines = 1,
        )
    }
}

@Composable
private fun CarSetupPanel(
    cfg: DynoConfig,
    onUpdateConfig: ((DynoConfig) -> DynoConfig) -> Unit,
) {
    var presetMenuOpen by remember { mutableStateOf(false) }
    var weightText by remember(cfg.presetId) { mutableStateOf(cfg.driverWeightLbs.roundToInt().toString()) }
    var tempText by remember(cfg.presetId) { mutableStateOf(cfg.ambientTempF.roundToInt().toString()) }
    var baroText by remember(cfg.presetId) { mutableStateOf(String.format(Locale.US, "%.2f", cfg.baroInHg)) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Vehicle preset dropdown
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Vehicle preset", style = MaterialTheme.typography.labelMedium)
            Box {
                OutlinedButton(
                    onClick = { presetMenuOpen = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(cfg.preset.label, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null)
                }
                DropdownMenu(expanded = presetMenuOpen, onDismissRequest = { presetMenuOpen = false }) {
                    DynoPresets.ALL.forEach { preset ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(preset.label, fontWeight = if (preset.id == cfg.presetId) FontWeight.Bold else FontWeight.Normal)
                                    Text(
                                        String.format(
                                            Locale.US,
                                            "Curb %,.0f lbs · FD %.3f · Cd %.2f",
                                            preset.curbWeightLbs,
                                            preset.finalDrive,
                                            preset.dragCoeff,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            onClick = {
                                presetMenuOpen = false
                                onUpdateConfig { it.copy(presetId = preset.id) }
                            },
                        )
                    }
                }
            }
        }

        // Gear selector
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Pull gear", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                cfg.preset.gearRatios.keys.sorted().forEach { g ->
                    FilterChip(
                        selected = cfg.gear == g,
                        onClick = { onUpdateConfig { it.copy(gear = g) } },
                        label = { Text("${gearOrdinal(g)} (${String.format(Locale.US, "%.2f", cfg.preset.gearRatios[g])})") },
                    )
                }
            }
        }

        // Driver + cargo weight
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                String.format(
                    Locale.US,
                    "Driver + cargo weight (total: %,.0f lbs)",
                    cfg.totalWeightLbs,
                ),
                style = MaterialTheme.typography.labelMedium,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val next = (cfg.driverWeightLbs - 25.0).coerceAtLeast(0.0)
                        weightText = next.roundToInt().toString()
                        onUpdateConfig { it.copy(driverWeightLbs = next) }
                    },
                ) { Text("-25") }
                OutlinedTextField(
                    value = weightText,
                    onValueChange = { raw ->
                        weightText = raw.filter { it.isDigit() }.take(4)
                        weightText.toDoubleOrNull()?.takeIf { it in 0.0..1500.0 }?.let { v ->
                            onUpdateConfig { it.copy(driverWeightLbs = v) }
                        }
                    },
                    suffix = { Text("lbs") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = {
                        val next = (cfg.driverWeightLbs + 25.0).coerceAtMost(1500.0)
                        weightText = next.roundToInt().toString()
                        onUpdateConfig { it.copy(driverWeightLbs = next) }
                    },
                ) { Text("+25") }
            }
        }

        // SAE weather correction
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("SAE J1349 correction", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Normalizes power to 77°F / 29.23 inHg standard day.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = cfg.saeCorrection,
                onCheckedChange = { on -> onUpdateConfig { it.copy(saeCorrection = on) } },
            )
        }
        if (cfg.saeCorrection) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = tempText,
                    onValueChange = { raw ->
                        tempText = raw.filterIndexed { i, c -> c.isDigit() || (c == '-' && i == 0) }.take(4)
                        tempText.toDoubleOrNull()?.takeIf { it in -40.0..150.0 }?.let { v ->
                            onUpdateConfig { it.copy(ambientTempF = v) }
                        }
                    },
                    label = { Text("Ambient") },
                    suffix = { Text("°F") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = baroText,
                    onValueChange = { raw ->
                        var dotSeen = false
                        baroText = raw.filter { c ->
                            when {
                                c.isDigit() -> true
                                c == '.' && !dotSeen -> { dotSeen = true; true }
                                else -> false
                            }
                        }.take(5)
                        baroText.toDoubleOrNull()?.takeIf { it in 18.0..32.0 }?.let { v ->
                            onUpdateConfig { it.copy(baroInHg = v) }
                        }
                    },
                    label = { Text("Baro") },
                    suffix = { Text("inHg") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Smoothing chips
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Curve smoothing", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Low" to 1, "Med" to 3, "High" to 5).forEach { (label, level) ->
                    FilterChip(
                        selected = cfg.smoothing == level,
                        onClick = { onUpdateConfig { it.copy(smoothing = level) } },
                        label = { Text(label) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroDynoCard(
    title: String,
    result: DynoResult,
    compare: SavedDynoPull?,
    onClearCompare: () -> Unit,
    onShare: () -> Unit,
) {
    CockpitCard(Modifier.fillMaxWidth(), borderColor = WhpColor.copy(alpha = 0.4f)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${result.vehicleLabel} · ${gearOrdinal(result.gear)} gear",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onShare) {
                    Icon(Icons.Filled.Share, contentDescription = "Share dyno sheet")
                }
            }

            // Big hero peak numbers
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                PeakMetric(
                    value = String.format(Locale.US, "%.0f", result.peakWhp),
                    unit = "WHP",
                    sub = String.format(Locale.US, "@ %,.0f rpm", result.peakWhpRpm),
                    color = WhpColor,
                    modifier = Modifier.weight(1f),
                )
                PeakMetric(
                    value = String.format(Locale.US, "%.0f", result.peakWtq),
                    unit = "WTQ",
                    sub = String.format(Locale.US, "@ %,.0f rpm", result.peakWtqRpm),
                    color = WtqColor,
                    modifier = Modifier.weight(1f),
                )
                result.peakBoostPsi?.let { boost ->
                    PeakMetric(
                        value = String.format(Locale.US, "%.1f", boost),
                        unit = "PSI",
                        sub = "peak boost",
                        color = BoostColor,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Compare delta banner
            if (compare != null) {
                val dWhp = result.peakWhp - compare.result.peakWhp
                val dWtq = result.peakWtq - compare.result.peakWtq
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "vs \"${compare.label}\"",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                String.format(Locale.US, "%+.0f whp", dWhp),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = if (dWhp >= 0.0) GainColor else LossColor,
                            )
                            Text(
                                String.format(Locale.US, "%+.0f wtq", dWtq),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = if (dWtq >= 0.0) GainColor else LossColor,
                            )
                        }
                    }
                    TextButton(onClick = onClearCompare) { Text("Clear") }
                }
            }

            // Dynojet-style dual-curve chart inside recessed OLED frame
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(RayColors.Bg, RoundedCornerShape(10.dp))
                    .border(1.dp, RayColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            ) {
                DynoChart(
                    primary = result,
                    compare = compare?.result,
                    modifier = Modifier.fillMaxWidth().height(232.dp),
                )
            }

            // Legend
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                LegendItem(label = "WHP", color = WhpColor, dashed = false)
                LegendItem(label = "WTQ", color = WtqColor, dashed = false)
                if (compare != null) {
                    LegendItem(label = "Compare", color = MaterialTheme.colorScheme.onSurfaceVariant, dashed = true)
                }
            }

            // Pull metadata footer
            Text(
                String.format(
                    Locale.US,
                    "%s gear · %,.0f lbs · SAE %.2f · %.1f Hz · %,.0f–%,.0f RPM",
                    gearOrdinal(result.gear),
                    result.totalWeightLbs,
                    result.saeFactor,
                    result.avgRateHz,
                    result.minRpm,
                    result.maxRpm,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PeakMetric(
    value: String,
    unit: String,
    sub: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                value,
                style = TabularStyle.copy(fontSize = 32.sp, fontWeight = FontWeight.ExtraBold),
                color = color,
                maxLines = 1,
            )
            Text(
                unit,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = color,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        Text(
            sub,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
private fun LegendItem(label: String, color: Color, dashed: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(Modifier.width(18.dp).height(4.dp)) {
            drawLine(
                color = color,
                start = Offset(0f, size.height / 2f),
                end = Offset(size.width, size.height / 2f),
                strokeWidth = 2.5.dp.toPx(),
                cap = StrokeCap.Round,
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(6f, 5f)) else null,
            )
        }
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DynoChart(
    primary: DynoResult,
    compare: DynoResult?,
    modifier: Modifier = Modifier,
) {
    val gridColor = RayColors.Border.copy(alpha = 0.55f)
    val mutedColor = RayColors.TextMuted
    val surfaceColor = RayColors.Bg
    val measurer = rememberTextMeasurer()

    Canvas(modifier) {
        val primaryPts = primary.points.filter { it.rpm.isFinite() && it.whp.isFinite() && it.wtq.isFinite() }
        if (primaryPts.size < 2 || size.width <= 0f || size.height <= 0f) return@Canvas
        val comparePts = compare?.points?.filter { it.rpm.isFinite() && it.whp.isFinite() && it.wtq.isFinite() }.orEmpty()

        val padLeft = 36.dp.toPx()
        val padRight = 10.dp.toPx()
        val padTop = 10.dp.toPx()
        val padBottom = 22.dp.toPx()
        val plotW = (size.width - padLeft - padRight).coerceAtLeast(1f)
        val plotH = (size.height - padTop - padBottom).coerceAtLeast(1f)

        val allPoints = if (comparePts.isNotEmpty()) primaryPts + comparePts else primaryPts
        val rawMinRpm = allPoints.minOf { it.rpm }
        val rawMaxRpm = allPoints.maxOf { it.rpm }
        val minRpm = floor(rawMinRpm / 500.0) * 500.0
        val maxRpm = max(ceil(rawMaxRpm / 500.0) * 500.0, minRpm + 1000.0)

        // Shared Y-axis for WHP and WTQ so the curves cross visually right at 5,252 RPM.
        val rawMaxVal = allPoints.maxOf { max(it.whp, it.wtq) }
        val yStep = when {
            rawMaxVal > 600.0 -> 200.0
            rawMaxVal > 350.0 -> 100.0
            else -> 50.0
        }
        val maxY = max(ceil(rawMaxVal * 1.08 / yStep) * yStep, yStep * 2.0)
        if (!maxY.isFinite() || maxY <= 0.0 || !maxRpm.isFinite() || !minRpm.isFinite() || maxRpm <= minRpm) return@Canvas

        fun xFor(rpm: Double): Float = padLeft + ((rpm - minRpm) / (maxRpm - minRpm)).toFloat().coerceIn(0f, 1f) * plotW
        fun yFor(v: Double): Float = padTop + plotH - (v / maxY).toFloat().coerceIn(0f, 1f) * plotH

        val labelStyle = TextStyle(fontSize = 10.sp, color = mutedColor, fontFamily = FontFamily.Monospace)

        // Horizontal power gridlines + Y ticks
        var yTick = 0.0
        while (yTick <= maxY + 1e-6) {
            val gy = yFor(yTick)
            drawLine(gridColor, Offset(padLeft, gy), Offset(padLeft + plotW, gy), strokeWidth = 1f)
            val txt = String.format(Locale.US, "%.0f", yTick)
            val measured = measurer.measure(txt, labelStyle)
            val maxYTop = size.height - measured.size.height
            if (maxYTop >= 0f && size.width >= measured.size.width) {
                drawText(
                    measured,
                    topLeft = Offset(
                        (padLeft - measured.size.width - 4.dp.toPx()).coerceAtLeast(0f),
                        (gy - measured.size.height / 2f).coerceIn(0f, maxYTop),
                    ),
                )
            }
            yTick += yStep
        }

        // Vertical RPM gridlines + X ticks every 1000 RPM
        val firstRpmTick = ceil(minRpm / 1000.0) * 1000.0
        var rpmTick = firstRpmTick
        while (rpmTick <= maxRpm + 1e-6) {
            val gx = xFor(rpmTick)
            drawLine(gridColor, Offset(gx, padTop), Offset(gx, padTop + plotH), strokeWidth = 1f)
            val txt = "${(rpmTick / 1000.0).roundToInt()}k"
            val measured = measurer.measure(txt, labelStyle)
            val maxXLeft = size.width - measured.size.width
            if (maxXLeft >= padLeft && size.height >= measured.size.height) {
                drawText(
                    measured,
                    topLeft = Offset(
                        (gx - measured.size.width / 2f).coerceIn(padLeft, maxXLeft),
                        (padTop + plotH + 4.dp.toPx()).coerceAtMost(size.height - measured.size.height),
                    ),
                )
            }
            rpmTick += 1000.0
        }

        // Subtle 5,252 RPM crossover marker
        if (5252.0 in minRpm..maxRpm) {
            val cx = xFor(5252.0)
            drawLine(
                color = mutedColor.copy(alpha = 0.35f),
                start = Offset(cx, padTop),
                end = Offset(cx, padTop + plotH),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
            )
            val crossLabel = measurer.measure("5252", labelStyle.copy(color = mutedColor.copy(alpha = 0.6f), fontSize = 9.sp))
            if (size.width >= crossLabel.size.width && size.height >= crossLabel.size.height) {
                drawText(
                    crossLabel,
                    topLeft = Offset(
                        (cx + 3.dp.toPx()).coerceIn(0f, size.width - crossLabel.size.width),
                        (padTop + 2.dp.toPx()).coerceIn(0f, size.height - crossLabel.size.height),
                    ),
                )
            }
        }

        fun buildCurve(pts: List<DynoPoint>, selector: (DynoPoint) -> Double): Path {
            val path = Path()
            pts.forEachIndexed { idx, p ->
                val x = xFor(p.rpm)
                val y = yFor(selector(p))
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            return path
        }

        val dash = PathEffect.dashPathEffect(floatArrayOf(12f, 8f))
        val compareStroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dash)
        val mainStroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Comparison overlay behind primary curves
        if (comparePts.size >= 2) {
            drawPath(buildCurve(comparePts) { it.wtq }, color = WtqColor.copy(alpha = 0.42f), style = compareStroke)
            drawPath(buildCurve(comparePts) { it.whp }, color = WhpColor.copy(alpha = 0.42f), style = compareStroke)
        }

        // Primary WTQ & WHP curves
        drawPath(buildCurve(primaryPts) { it.wtq }, color = WtqColor, style = mainStroke)
        drawPath(buildCurve(primaryPts) { it.whp }, color = WhpColor, style = mainStroke)

        // Peak dots on primary curves
        if (primary.peakWtqRpm.isFinite() && primary.peakWtq.isFinite()) {
            val wtqPeak = Offset(xFor(primary.peakWtqRpm), yFor(primary.peakWtq))
            drawCircle(surfaceColor, radius = 5.5.dp.toPx(), center = wtqPeak)
            drawCircle(WtqColor, radius = 3.8.dp.toPx(), center = wtqPeak)
        }
        if (primary.peakWhpRpm.isFinite() && primary.peakWhp.isFinite()) {
            val whpPeak = Offset(xFor(primary.peakWhpRpm), yFor(primary.peakWhp))
            drawCircle(surfaceColor, radius = 5.5.dp.toPx(), center = whpPeak)
            drawCircle(WhpColor, radius = 3.8.dp.toPx(), center = whpPeak)
        }
    }
}

@Composable
private fun DynoHistoryCard(
    pull: SavedDynoPull,
    selected: Boolean,
    comparing: Boolean,
    onSelect: () -> Unit,
    onToggleCompare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val r = pull.result
    CockpitCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = if (selected) WhpColor else RayColors.Border,
        containerColor = if (selected) RayColors.CardElevated else RayColors.Card,
        onClick = onSelect,
    ) {
        Column(Modifier.padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(pull.label, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${pull.whenText} · ${pull.source}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onRename) { Icon(Icons.Filled.Edit, contentDescription = "Rename pull") }
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "Delete pull") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        String.format(Locale.US, "%.0f whp", r.peakWhp),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = WhpColor,
                    )
                    Text(
                        String.format(Locale.US, "%.0f wtq", r.peakWtq),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = WtqColor,
                    )
                    r.peakBoostPsi?.let { b ->
                        Text(
                            String.format(Locale.US, "%.1f psi", b),
                            fontFamily = FontFamily.Monospace,
                            color = BoostColor,
                        )
                    }
                    Text(
                        "${gearOrdinal(r.gear)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilterChip(
                    selected = comparing,
                    onClick = onToggleCompare,
                    label = { Text(if (comparing) "Comparing" else "Compare") },
                )
            }
        }
    }
}

@Composable
private fun LogImportDialog(
    files: List<File>,
    onDismiss: () -> Unit,
    onPick: (File) -> Unit,
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Dyno from saved log") },
        text = {
            if (files.isEmpty()) {
                Text("No saved CSV logs yet. Record a log on the Live or Logs tab first.")
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().height(min(files.size * 68, 320).dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(files, key = { it.name }) { file ->
                        CockpitCard(
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = RayColors.Surface,
                            onClick = { onPick(file) },
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Text(file.name, style = TabularStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = RayColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(file.lastModified())) +
                                        " · " + Formatter.formatShortFileSize(context, file.length()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = RayColors.TextMuted,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun RenamePullDialog(
    initial: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename pull") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Label") },
                placeholder = { Text("e.g. Stock 91, Stage 1 93, E60 rev3") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(text) },
                enabled = text.trim().isNotEmpty(),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun gearOrdinal(gear: Int): String = when (gear) {
    1 -> "1st"
    2 -> "2nd"
    3 -> "3rd"
    else -> "${gear}th"
}

private fun shareDynoSlip(
    context: Context,
    label: String,
    r: DynoResult,
    compare: SavedDynoPull?,
) {
    val text = buildString {
        appendLine("RayTuned Virtual Dyno — $label")
        appendLine("${r.vehicleLabel} · ${gearOrdinal(r.gear)} Gear")
        appendLine(String.format(Locale.US, "Peak Power:  %.0f whp @ %,.0f rpm", r.peakWhp, r.peakWhpRpm))
        appendLine(String.format(Locale.US, "Peak Torque: %.0f wtq @ %,.0f rpm", r.peakWtq, r.peakWtqRpm))
        r.peakBoostPsi?.let { appendLine(String.format(Locale.US, "Peak Boost:  %.1f psi", it)) }
        if (compare != null) {
            appendLine(
                String.format(
                    Locale.US,
                    "vs %s: %+.0f whp / %+.0f wtq",
                    compare.label,
                    r.peakWhp - compare.result.peakWhp,
                    r.peakWtq - compare.result.peakWtq,
                ),
            )
        }
        append(
            String.format(
                Locale.US,
                "Range: %,.0f–%,.0f rpm · %.0f lbs · SAE %.2f · %.1f Hz",
                r.minRpm,
                r.maxRpm,
                r.totalWeightLbs,
                r.saeFactor,
                r.avgRateHz,
            ),
        )
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "RayTuned Virtual Dyno — $label")
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "Share dyno slip"))
}
