package com.raytunes.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.TransportChoice
import com.raytunes.UiState
import com.raytunes.params.ParamSource
import com.raytunes.vehicle.Platform

@Composable
fun ConnectScreen(state: UiState, vm: MainViewModel) {
    val disconnected = state.connection == ConnectionState.Disconnected
    var consoleExpanded by rememberSaveable { mutableStateOf(false) }

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Vehicle & Connection Hero Card (shown at top when connecting / waiting / connected)
        when (state.connection) {
            ConnectionState.Connected -> {
                ConnectedHeroCard(state = state, onDisconnect = { vm.disconnect() })
                val platform = state.ecuInfo?.vehicle?.platform
                if (platform == Platform.BRZ_GEN1 || platform == Platform.BRZ_GEN2) {
                    BrzFastLogTestCard(state = state, onRunProbe = { vm.runFastLoggingProbe() })
                }
            }
            ConnectionState.Connecting -> {
                CockpitCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = RayColors.Amber.copy(alpha = 0.45f),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp, color = RayColors.Amber)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                StatusPill("CONNECTING", RayColors.Amber, RayColors.AmberDim, dot = true)
                                Text("Opening adapter & querying ECU…", style = MaterialTheme.typography.bodySmall, color = RayColors.TextSecondary)
                            }
                        }
                        OutlinedButton(onClick = { vm.disconnect() }, modifier = Modifier.fillMaxWidth()) {
                            Text("Cancel")
                        }
                    }
                }
            }
            ConnectionState.WaitingForCar -> {
                CockpitCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = RayColors.Amber.copy(alpha = 0.5f),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp, color = RayColors.Amber)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                StatusPill("WAITING FOR IGNITION", RayColors.Amber, RayColors.AmberDim, dot = true)
                                Text(
                                    "Adapter connected. Turn the ignition ON (engine off or running).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = RayColors.TextSecondary,
                                )
                            }
                        }
                        OutlinedButton(onClick = { vm.disconnect() }, modifier = Modifier.fillMaxWidth()) {
                            Text("Cancel")
                        }
                    }
                }
            }
            ConnectionState.Disconnected -> Unit
        }

        // Error banner if present
        state.error?.let { err ->
            CockpitCard(
                modifier = Modifier.fillMaxWidth(),
                borderColor = RayColors.Red.copy(alpha = 0.6f),
                containerColor = RayColors.RedDim,
            ) {
                Text(
                    err,
                    color = RayColors.Red,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        // 2. Adapter Selector Card
        CockpitCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader(
                    title = "Adapter",
                    trailing = {
                        TextButton(onClick = { vm.refreshUsb(); vm.refreshBluetooth() }) {
                            Text("Re-check", fontSize = 12.sp)
                        }
                    },
                )

                AdapterOptionTile(
                    label = "OBDX Pro VX (USB)",
                    detail = "100 Hz fast logging, codes, ROM backup & write over cable",
                    pillText = if (state.usbVxPresent) "Detected" else "Not detected",
                    pillColor = if (state.usbVxPresent) RayColors.Green else RayColors.TextMuted,
                    pillBg = if (state.usbVxPresent) RayColors.GreenDim else RayColors.CardElevated,
                    selected = state.transport == TransportChoice.ObdxVxUsb,
                    enabled = disconnected,
                ) { vm.selectTransport(TransportChoice.ObdxVxUsb) }

                AdapterOptionTile(
                    label = "Bluetooth OBD adapter",
                    detail = "OBDX Pro VX (DVI fast logging + ROM read), OBDLink, vLinker, ELM327",
                    pillText = when {
                        !state.btPermission -> "Permission needed"
                        !state.btEnabled -> "BT off"
                        state.btDevices.isNotEmpty() -> "${state.btDevices.size} paired"
                        else -> "No devices"
                    },
                    pillColor = if (state.btPermission && state.btEnabled && state.btDevices.isNotEmpty()) RayColors.Blue else RayColors.TextMuted,
                    pillBg = if (state.btPermission && state.btEnabled && state.btDevices.isNotEmpty()) RayColors.BlueDim else RayColors.CardElevated,
                    selected = state.transport == TransportChoice.Bluetooth,
                    enabled = disconnected,
                ) { vm.selectTransport(TransportChoice.Bluetooth) }

                AdapterOptionTile(
                    label = "Tactrix OpenPort 2.0 (USB) · BETA",
                    detail = "Logging, codes, ROM backup · genuine cable recommended",
                    pillText = if (state.openPortPresent) "Detected" else "Not detected",
                    pillColor = if (state.openPortPresent) RayColors.Green else RayColors.TextMuted,
                    pillBg = if (state.openPortPresent) RayColors.GreenDim else RayColors.CardElevated,
                    selected = state.transport == TransportChoice.OpenPort,
                    enabled = disconnected,
                ) { vm.selectTransport(TransportChoice.OpenPort) }

                if (disconnected) {
                    Spacer(Modifier.height(2.dp))
                    Button(
                        onClick = { vm.connect() },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Connect", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                }
            }
        }

        // 3. Bluetooth Picker Card (when Bluetooth is selected)
        if (state.transport == TransportChoice.Bluetooth) {
            BluetoothPicker(state, vm, disconnected)
        }

        // 4. Collapsible Developer Console Card (collapsed by default)
        CockpitCard(
            modifier = Modifier.fillMaxWidth(),
            borderColor = RayColors.BorderSubtle,
            containerColor = RayColors.Surface,
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "DEVELOPER CONSOLE",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                        ),
                        color = RayColors.TextSecondary,
                    )
                    Spacer(Modifier.width(8.dp))
                    StatusPill(
                        text = "${state.console.size} lines",
                        color = RayColors.TextMuted,
                        bgColor = RayColors.CardElevated,
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { consoleExpanded = !consoleExpanded }) {
                        Text(if (consoleExpanded) "Hide" else "Show")
                    }
                }

                if (consoleExpanded) {
                    HorizontalDivider(color = RayColors.BorderSubtle)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Show raw traffic", style = MaterialTheme.typography.bodyMedium, color = RayColors.TextPrimary)
                            Text(
                                "Prints every adapter frame for protocol diagnostics.",
                                style = MaterialTheme.typography.bodySmall,
                                color = RayColors.TextMuted,
                            )
                        }
                        Switch(checked = state.showTraffic, onCheckedChange = { vm.setShowTraffic(it) })
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { vm.clearConsole() }) { Text("Clear log") }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(240.dp)
                            .background(RayColors.Bg, RoundedCornerShape(10.dp))
                            .border(1.dp, RayColors.Border, RoundedCornerShape(10.dp))
                            .padding(10.dp)
                            .verticalScroll(rememberScrollState(), reverseScrolling = true),
                    ) {
                        Text(
                            state.console.joinToString("\n").ifEmpty { "No console output yet." },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = RayColors.TextSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectedHeroCard(state: UiState, onDisconnect: () -> Unit) {
    val info = state.ecuInfo
    val isSubUdsOnly = state.available.isNotEmpty() && state.available.all { it.source is ParamSource.SubUds }
    CockpitCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = RayColors.Green.copy(alpha = 0.45f),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusPill("CONNECTED", RayColors.Green, RayColors.GreenDim, dot = true)
                Spacer(Modifier.weight(1f))
                if (info?.vehicle?.tuningSupported == true) {
                    StatusPill("TUNING READY", RayColors.Blue, RayColors.BlueDim)
                }
            }

            if (info != null) {
                val vehicle = info.vehicle
                val match = state.ecuMatch
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            vehicle.name,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = RayColors.TextPrimary,
                        )
                        if (match != null && match.note.isNotEmpty()) {
                            StatusPill(match.note, RayColors.Blue, RayColors.BlueDim)
                        }
                    }
                    Text(
                        vehicle.platform.supportNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (vehicle.tuningSupported) RayColors.Green else RayColors.TextSecondary,
                    )
                    if (match != null && !match.found && info.isSubaruEcu) {
                        Text(
                            match.whyStandard,
                            style = MaterialTheme.typography.bodySmall,
                            color = RayColors.Amber,
                        )
                    }
                }

                HorizontalDivider(color = RayColors.BorderSubtle)

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SpecRow("Calibration ID", info.calId ?: info.romId ?: "not reported")
                    SpecRow("ECU ID", info.romId ?: info.udsEcuId ?: "not reported")
                    SpecRow("VIN", info.vin ?: "not reported")
                    SpecRow("Interface", info.transportName)
                    SpecRow(
                        if (isSubUdsOnly) "SUBUDS Channels" else "Supported Values",
                        "${state.available.size}",
                    )
                }
            }

            OutlinedButton(
                onClick = onDisconnect,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text("Disconnect", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun SpecRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            modifier = Modifier.width(128.dp),
            style = MaterialTheme.typography.bodySmall,
            color = RayColors.TextMuted,
        )
        Text(
            value,
            style = TabularStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = RayColors.TextPrimary,
        )
    }
}

@Composable
private fun AdapterOptionTile(
    label: String,
    detail: String,
    pillText: String,
    pillColor: androidx.compose.ui.graphics.Color,
    pillBg: androidx.compose.ui.graphics.Color,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) RayColors.CardElevated else RayColors.Surface,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) RayColors.Blue else RayColors.BorderSubtle,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            RadioButton(selected = selected, onClick = onClick, enabled = enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = RayColors.TextPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    StatusPill(pillText, pillColor, pillBg)
                }
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun BluetoothPicker(state: UiState, vm: MainViewModel, enabled: Boolean) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        vm.refreshBluetooth()
    }
    CockpitCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader(
                title = "Bluetooth Adapter",
                subtitle = "Bluetooth is for logging and codes. An OBDX Pro VX can also read the ROM. Writing a tune always needs a wired cable.",
            )
            when {
                !state.btPermission -> Button(onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        launcher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                    } else {
                        vm.refreshBluetooth()
                    }
                }) { Text("Allow Bluetooth access") }
                !state.btEnabled -> Text(
                    "Bluetooth is turned off. Turn it on, then tap Re-check.",
                    color = RayColors.Red,
                    style = MaterialTheme.typography.bodySmall,
                )
                state.btDevices.isEmpty() -> Text(
                    "No paired adapters. Plug the adapter into the car, pair it in phone Settings → Connections → Bluetooth (PIN is usually 1234 or 0000), then tap Re-check.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextSecondary,
                )
                else -> {
                    state.btDevices.forEach { d ->
                        val isSelected = state.btAddress == d.address
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = enabled) { vm.selectBluetoothDevice(d.address) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) RayColors.CardElevated else RayColors.Surface,
                            border = BorderStroke(
                                1.dp,
                                if (isSelected) RayColors.Blue else RayColors.BorderSubtle,
                            ),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { vm.selectBluetoothDevice(d.address) },
                                    enabled = enabled,
                                )
                                Column {
                                    Text(d.name, fontWeight = FontWeight.Medium, color = RayColors.TextPrimary)
                                    Text(d.address, style = TabularStyle.copy(fontSize = 11.sp), color = RayColors.TextMuted)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrzFastLogTestCard(state: UiState, onRunProbe: () -> Unit) {
    val context = LocalContext.current
    val probe = state.fastProbe
    CockpitCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = RayColors.Blue.copy(alpha = 0.5f),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "BRZ / FR-S / 86 Fast Logging Test",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = RayColors.TextPrimary,
                )
                StatusPill("READ-ONLY", RayColors.Blue, RayColors.BlueDim)
            }
            Text(
                "Run this quick 3-second read-only probe to check 100 Hz logging support on your car, then tap Share Report to send the results back.",
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.TextSecondary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onRunProbe,
                    enabled = !probe.busy && !state.romBackup.busy && !state.romWrite.busy,
                ) {
                    if (probe.busy) {
                        CircularProgressIndicator(
                            Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = RayColors.TextPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Running Probe…")
                    } else {
                        Text(if (probe.report == null) "Run Probe Test" else "Run Again", fontWeight = FontWeight.Bold)
                    }
                }
                val report = probe.report
                if (!probe.busy && report != null) {
                    OutlinedButton(onClick = {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "RayTuned BRZ/86 Fast Logging Probe")
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        context.startActivity(Intent.createChooser(send, "Share Probe Report"))
                    }) {
                        Text("Share Report", fontWeight = FontWeight.Bold)
                    }
                }
            }
            probe.error?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = RayColors.Red)
            }
            probe.report?.let { report ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = RayColors.Surface,
                    border = BorderStroke(1.dp, RayColors.BorderSubtle),
                ) {
                    Text(
                        report,
                        modifier = Modifier.padding(10.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = RayColors.TextSecondary,
                    )
                }
            }
        }
    }
}
