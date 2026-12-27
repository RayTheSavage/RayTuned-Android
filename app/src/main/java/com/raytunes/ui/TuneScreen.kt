package com.raytunes.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.BuildConfig
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.SubUdsInfo
import com.raytunes.UiState
import com.raytunes.protocol.LaunchControlKind
import com.raytunes.protocol.LaunchRpm
import com.raytunes.protocol.LaunchRpmMaps
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Tuning tools: ROM backup (and, on a bench, ROM writing) and SUBUDS logger definitions updater.
 */
@Composable
fun TuneScreen(state: UiState, vm: MainViewModel) {
    val context = LocalContext.current
    LaunchedEffect(state.toast) {
        state.toast?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            vm.toastShown()
        }
    }
    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RomBackupCard(state, vm)

        LaunchControlCard(state, vm)

        SubUdsUpdatesCard(state.subUds, vm)

        Text(
            "RayTuned ${BuildConfig.VERSION_NAME}",
            style = TabularStyle.copy(fontSize = 11.sp),
            color = RayColors.TextMuted,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
        )
    }
}

/** On-the-fly Launch Control RPM adjustment via SSM `0xA8`/`0xB8` (Kind B per-map & Kind A single). */
@Composable
private fun LaunchControlCard(state: UiState, vm: MainViewModel) {
    val lc = state.launchControl
    val kind = lc.kind
    val connected = state.connection == ConnectionState.Connected
    val romBusy = state.romBackup.busy || state.romWrite.busy

    // Check live speed from telemetry (or last OBD speed read) so controls are blocked while moving.
    val liveSpeedKph = (state.live["subuds_J13"] ?: state.live["subuds_P9"])
        ?: state.live["speed"]?.let { it / 0.621371 }
        ?: lc.speedKph
    val moving = liveSpeedKph != null && liveSpeedKph > 1.0

    CockpitCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader(title = "Launch Control RPM")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val isBrz = kind is LaunchControlKind.BrzPerMap ||
                    state.ecuInfo?.vehicle?.platform == com.raytunes.vehicle.Platform.BRZ_GEN1
                StatusPill(
                    if (isBrz) "13–20 BRZ / 86 6MT" else "15–21 WRX 6MT",
                    RayColors.Blue,
                    RayColors.BlueDim,
                )
                when (kind) {
                    is LaunchControlKind.BrzPerMap -> {
                        StatusPill("${kind.found.state.maps} Maps · Beta", RayColors.Amber, RayColors.AmberDim)
                    }
                    is LaunchControlKind.PerMap -> {
                        StatusPill("${kind.state.maps} Maps", RayColors.Green, RayColors.GreenDim)
                    }
                    is LaunchControlKind.Single -> {
                        StatusPill("Supported", RayColors.Green, RayColors.GreenDim)
                    }
                    is LaunchControlKind.Unsupported -> {
                        StatusPill("Not in ROM", RayColors.TextMuted, RayColors.CardElevated)
                    }
                    null -> Unit
                }
            }
            Text(
                when (kind) {
                    is LaunchControlKind.BrzPerMap ->
                        "Per-map launch control (beta — tested in emulator, not yet confirmed on a real car). Tap a map below to adjust its standing launch RPM in RAM."
                    is LaunchControlKind.PerMap ->
                        "Tap a map below to adjust its standing launch control RPM live in RAM (no reflash required)."
                    is LaunchControlKind.Single ->
                        "Adjust the standing launch control rev limit live in RAM (no reflash required). If this tune has maps, this goes for all of them."
                    else ->
                        "Adjust the standing launch control rev limit live in RAM on 2015–2021 manual WRX and 2013–2020 manual BRZ / FR-S / 86 ROMs built with phone Launch Control."
                },
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.TextSecondary,
            )

            if (!connected) {
                Text(
                    "Connect to the car first (Connect tab) to read or adjust Launch Control RPM.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextMuted,
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { vm.readLaunchControl() },
                        enabled = !lc.busy && !romBusy,
                    ) {
                        Text(if (lc.busy) "Working…" else "Read from ECU")
                    }
                    when (kind) {
                        is LaunchControlKind.BrzPerMap -> Text(
                            "KEPT: ${kind.found.keptHex()}",
                            style = TabularStyle.copy(fontSize = 11.sp),
                            color = RayColors.TextMuted,
                        )
                        is LaunchControlKind.PerMap -> Text(
                            "ECU: ${kind.state.headerHex()}",
                            style = TabularStyle.copy(fontSize = 11.sp),
                            color = RayColors.TextMuted,
                        )
                        is LaunchControlKind.Single -> Text(
                            "ECU: ${kind.state.rawHex()}",
                            style = TabularStyle.copy(fontSize = 11.sp),
                            color = RayColors.TextMuted,
                        )
                        is LaunchControlKind.Unsupported -> Text(
                            "ECU: ${kind.rawHex}",
                            style = TabularStyle.copy(fontSize = 11.sp),
                            color = RayColors.TextMuted,
                        )
                        null -> Unit
                    }
                }

                when (kind) {
                    is LaunchControlKind.BrzPerMap -> LaunchControlPerMapBody(
                        ecu = kind.found.state,
                        engineRunning = lc.engineRunning,
                        moving = moving,
                        busy = lc.busy || romBusy,
                        startsOnLastMap = kind.found.startsOnLastMap,
                        onSetMap = { m, rpm -> vm.setLaunchControlRpm(rpm = rpm, map = m) },
                        onResetAll = { vm.resetAllLaunchControlMaps() },
                    )
                    is LaunchControlKind.PerMap -> LaunchControlPerMapBody(
                        ecu = kind.state,
                        engineRunning = lc.engineRunning,
                        moving = moving,
                        busy = lc.busy || romBusy,
                        startsOnLastMap = null,
                        onSetMap = { m, rpm -> vm.setLaunchControlRpm(rpm = rpm, map = m) },
                        onResetAll = { vm.resetAllLaunchControlMaps() },
                    )
                    is LaunchControlKind.Single -> LaunchControlSingleBody(
                        ecu = kind.state,
                        engineRunning = lc.engineRunning,
                        moving = moving,
                        busy = lc.busy || romBusy,
                        onSet = { rpm -> vm.setLaunchControlRpm(rpm = rpm) },
                    )
                    else -> Unit
                }
            }

            lc.message?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (lc.error) RayColors.Red else RayColors.Green,
                )
            }
        }
    }
}

@Composable
private fun LaunchControlPerMapBody(
    ecu: LaunchRpmMaps.State,
    engineRunning: Boolean?,
    moving: Boolean,
    busy: Boolean,
    startsOnLastMap: Boolean?,
    onSetMap: (Int, Int?) -> Unit,
    onResetAll: () -> Unit,
) {
    // Default selected map to active map if valid & enabled, else first enabled map.
    val defaultMap = remember(ecu.maps, ecu.map) {
        val active = ecu.map.takeIf { it in 1..ecu.maps && !ecu.off(it) }
        active ?: (1..ecu.maps).firstOrNull { !ecu.off(it) } ?: 1
    }
    var selectedMap by remember(ecu.maps) { mutableIntStateOf(defaultMap) }
    if (selectedMap !in 1..ecu.maps) selectedMap = defaultMap

    val selectedOff = ecu.off(selectedMap)
    val minRpm = ecu.leastRpm
    val maxRpm = ecu.mostRpm
    var targetRpm by remember(selectedMap, ecu.phoneRpm(selectedMap), ecu.romRpm(selectedMap), minRpm, maxRpm) {
        mutableIntStateOf((ecu.rpm(selectedMap) ?: 4000).coerceIn(minRpm, maxRpm))
    }

    HorizontalDivider(color = RayColors.BorderSubtle)

    if (engineRunning == false || ecu.map !in 1..ecu.maps) {
        Text(
            "Start the engine to see the map in use.",
            style = MaterialTheme.typography.bodySmall,
            color = RayColors.Amber,
        )
    }
    startsOnLastMap?.let { lastMap ->
        Text(
            if (lastMap) "This tune starts on the last map used." else "This tune always starts on Map 1.",
            style = MaterialTheme.typography.bodySmall,
            color = RayColors.TextMuted,
        )
    }

    // One row per map (1..ecu.maps), marking the active map and greying out maps where LC is off in ROM.
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (m in 1..ecu.maps) {
            val isOff = ecu.off(m)
            val isActive = engineRunning != false && ecu.map in 1..ecu.maps && ecu.map == m
            val isSelected = selectedMap == m && !isOff
            val phone = ecu.phoneRpm(m)
            val effective = ecu.rpm(m)

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (!isOff) Modifier.clickable { selectedMap = m } else Modifier),
                shape = RoundedCornerShape(10.dp),
                color = when {
                    isOff -> RayColors.Surface
                    isSelected -> RayColors.CardElevated
                    else -> RayColors.Card
                },
                border = BorderStroke(
                    width = if (isSelected) 1.5.dp else 1.dp,
                    color = when {
                        isOff -> RayColors.BorderSubtle
                        isSelected -> RayColors.Blue
                        isActive -> RayColors.Green.copy(alpha = 0.55f)
                        else -> RayColors.Border
                    },
                ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "Map $m",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isOff) RayColors.TextMuted else RayColors.TextPrimary,
                            )
                            if (isActive) {
                                StatusPill("IN USE", RayColors.Green, RayColors.GreenDim)
                            }
                        }
                        Text(
                            when {
                                isOff -> "Off in this tune"
                                phone != null -> "Set from phone (tune: ${String.format(Locale.US, "%,d", ecu.romRpm(m) ?: 0)})"
                                else -> "From tune"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                isOff -> RayColors.TextMuted
                                phone != null -> RayColors.Blue
                                else -> RayColors.TextSecondary
                            },
                        )
                    }
                    Text(
                        if (isOff || effective == null) "OFF" else String.format(Locale.US, "%,d RPM", effective),
                        style = TabularStyle.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold),
                        color = when {
                            isOff -> RayColors.TextMuted
                            isActive -> RayColors.Green
                            phone != null -> RayColors.Blue
                            else -> RayColors.TextPrimary
                        },
                    )
                }
            }
        }
    }

    if (moving) {
        Text(
            "Car is moving — come to a complete stop (0 mph) with the engine running to change Launch Control RPM.",
            style = MaterialTheme.typography.bodySmall,
            color = RayColors.Amber,
        )
    } else if (!selectedOff) {
        val stepCount = (((maxRpm - minRpm) / 50) - 1).coerceAtLeast(0)
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Map $selectedMap setpoint (${String.format(Locale.US, "%,d–%,d", minRpm, maxRpm)} RPM)",
                style = MaterialTheme.typography.labelMedium,
                color = RayColors.TextSecondary,
            )
            Text(
                String.format(Locale.US, "%,d RPM", targetRpm),
                style = TabularStyle.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold),
                color = RayColors.Blue,
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = { targetRpm = (targetRpm - 50).coerceAtLeast(minRpm) },
                enabled = !busy && targetRpm > minRpm,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text("-50") }
            Slider(
                value = targetRpm.toFloat(),
                onValueChange = { raw ->
                    targetRpm = ((raw / 50f).roundToInt() * 50).coerceIn(minRpm, maxRpm)
                },
                valueRange = minRpm.toFloat()..maxRpm.toFloat(),
                steps = stepCount,
                enabled = !busy,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = { targetRpm = (targetRpm + 50).coerceAtMost(maxRpm) },
                enabled = !busy && targetRpm < maxRpm,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text("+50") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onSetMap(selectedMap, targetRpm) },
                enabled = !busy,
            ) {
                Text("Set Map $selectedMap", fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = { onSetMap(selectedMap, null) },
                enabled = !busy,
            ) {
                Text("Reset Map $selectedMap")
            }
        }
        TextButton(
            onClick = onResetAll,
            enabled = !busy,
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
        ) {
            Text("Reset all maps to tune defaults", color = RayColors.TextSecondary)
        }
    }
}

@Composable
private fun LaunchControlSingleBody(
    ecu: LaunchRpm.State,
    engineRunning: Boolean?,
    moving: Boolean,
    busy: Boolean,
    onSet: (Int?) -> Unit,
) {
    val minRpm = ecu.leastRpm
    val maxRpm = ecu.mostRpm
    var targetRpm by remember(ecu.leastRpm, ecu.mostRpm, ecu.phoneRpm, ecu.romRpm) {
        mutableIntStateOf((ecu.phoneRpm ?: ecu.romRpm).coerceIn(minRpm, maxRpm))
    }

    HorizontalDivider(color = RayColors.BorderSubtle)
    // Always display what the ECU actually reported, never just what was requested.
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.weight(1f)) {
            Text("Active in ECU", style = MaterialTheme.typography.labelSmall, color = RayColors.TextMuted)
            Text(
                when {
                    engineRunning == false -> "Start engine"
                    ecu.mapLaunchOff -> "Off on map"
                    else -> String.format(Locale.US, "%,d RPM", ecu.nowRpm ?: ecu.romRpm)
                },
                style = TabularStyle.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold),
                color = if (ecu.mapLaunchOff || engineRunning == false) RayColors.Amber else RayColors.Green,
            )
        }
        Column(Modifier.weight(1f)) {
            Text("Phone stored", style = MaterialTheme.typography.labelSmall, color = RayColors.TextMuted)
            Text(
                ecu.phoneRpm?.let { String.format(Locale.US, "%,d RPM", it) } ?: "ROM default",
                style = TabularStyle.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                color = RayColors.TextPrimary,
            )
        }
        Column(Modifier.weight(1f)) {
            Text("ROM default", style = MaterialTheme.typography.labelSmall, color = RayColors.TextMuted)
            Text(
                String.format(Locale.US, "%,d RPM", ecu.romRpm),
                style = TabularStyle.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                color = RayColors.TextSecondary,
            )
        }
    }

    if (moving) {
        Text(
            "Car is moving — come to a complete stop (0 mph) with the engine running to change Launch Control RPM.",
            style = MaterialTheme.typography.bodySmall,
            color = RayColors.Amber,
        )
    } else {
        val stepCount = (((maxRpm - minRpm) / 50) - 1).coerceAtLeast(0)
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "New setpoint (${String.format(Locale.US, "%,d–%,d", minRpm, maxRpm)} RPM)",
                style = MaterialTheme.typography.labelMedium,
                color = RayColors.TextSecondary,
            )
            Text(
                String.format(Locale.US, "%,d RPM", targetRpm),
                style = TabularStyle.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold),
                color = RayColors.Blue,
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = { targetRpm = (targetRpm - 50).coerceAtLeast(minRpm) },
                enabled = !busy && targetRpm > minRpm,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text("-50") }
            Slider(
                value = targetRpm.toFloat(),
                onValueChange = { raw ->
                    targetRpm = ((raw / 50f).roundToInt() * 50).coerceIn(minRpm, maxRpm)
                },
                valueRange = minRpm.toFloat()..maxRpm.toFloat(),
                steps = stepCount,
                enabled = !busy,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = { targetRpm = (targetRpm + 50).coerceAtMost(maxRpm) },
                enabled = !busy && targetRpm < maxRpm,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) { Text("+50") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onSet(targetRpm) },
                enabled = !busy,
            ) {
                Text("Set Launch RPM", fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = { onSet(null) },
                enabled = !busy,
            ) {
                Text("Use ROM Default")
            }
        }
    }
}

/** Checks for updates to, imports, or resets `DIT_Logger_SUBUDS.xml`. */
@Composable
private fun SubUdsUpdatesCard(info: SubUdsInfo, vm: MainViewModel) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.importSubUdsFile(uri)
    }

    CockpitCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader(title = "SUBUDS logger definitions")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(
                    text = if (info.hasOverride) "Updated · ${info.source}" else "Built-in",
                    color = if (info.hasOverride) RayColors.Green else RayColors.TextSecondary,
                    bgColor = if (info.hasOverride) RayColors.GreenDim else RayColors.CardElevated,
                )
                if (info.paramCount > 0) {
                    StatusPill(
                        text = "${info.paramCount} params · ${info.ecuCount} ECUs",
                        color = RayColors.Blue,
                        bgColor = RayColors.BlueDim,
                    )
                }
            }
            Text(
                "Defines high-speed Subaru RAM logging channels across WRX (FA20DIT / FA24DIT) and BRZ / 86 / NA H4 calibrations.",
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.TextSecondary,
            )
            info.updatedAt?.let { stamp ->
                Text(
                    "Last updated: $stamp",
                    style = TabularStyle.copy(fontSize = 11.sp),
                    color = RayColors.TextMuted,
                )
            }
            info.message?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        info.error -> RayColors.Red
                        info.busy -> RayColors.Blue
                        else -> RayColors.Green
                    },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { vm.updateSubUdsFromGitHub() }, enabled = !info.busy) {
                    Text(if (info.busy) "Working…" else "Check & Update", fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = { picker.launch(arrayOf("text/xml", "application/xml", "*/*")) },
                    enabled = !info.busy,
                ) {
                    Text("Import XML")
                }
            }
            if (info.hasOverride) {
                TextButton(onClick = { vm.resetSubUdsToBuiltIn() }, enabled = !info.busy) {
                    Text("Reset to built-in", color = RayColors.TextSecondary)
                }
            }
            HorizontalDivider(color = RayColors.BorderSubtle)
            Text(
                "Updates are fetched from Jengacat's open-source subaru-dit-defs & subaru-h4na-defs repositories on GitHub (GPL-3.0). " +
                    "All credit for the SUBUDS logger definitions goes to Jengacat and contributors.",
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.TextMuted,
            )
        }
    }
}
