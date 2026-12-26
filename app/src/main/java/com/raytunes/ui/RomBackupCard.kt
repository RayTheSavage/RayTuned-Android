package com.raytunes.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.UiState
import com.raytunes.rom.RomMetadata
import com.raytunes.rom.RomMetadataStore
import com.raytunes.session.EngineFlasher
import com.raytunes.session.WritePreflight
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * ROM backup: reads the car's ROM twice over a wired cable (or OBDX Pro VX), compares, checks and
 * saves it, then it can be shared like a log. Read-only.
 *
 * Write ROM only shows up when [UiState.canWriteRom] is true: EngineFlasher.WRITE_ENABLED is on
 * AND RayTuned has a SecurityAccess key for this car's calibration. **Bench ECU only** — see the
 * warnings on EngineFlasher and FlashBlockCipher. It writes a saved ROM back over the bootloader,
 * then reads the ECU's flash back and checks it matches, the same read-back-and-compare rule as a
 * backup.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RomBackupCard(state: UiState, vm: MainViewModel) {
    val context = LocalContext.current
    // Android 13+: the read/write progress notification needs permission. The job is protected either way.
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val importRomPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.importRomFile(uri)
    }
    fun askToShowProgress() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    val b = state.romBackup
    val w = state.romWrite
    var confirmStart by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<File?>(null) }
    var editMetaFile by remember { mutableStateOf<File?>(null) }
    var pickWriteFile by remember { mutableStateOf(false) }
    var confirmWriteFile by remember { mutableStateOf<File?>(null) }
    var pickRecoveryFile by remember { mutableStateOf(false) }
    var confirmRecoveryFile by remember { mutableStateOf<File?>(null) }
    var showAll by remember { mutableStateOf(false) }

    val carGroups = remember(state.romFiles, state.romMetadata, state.ecuInfo?.vin) {
        RomMetadataStore.groupByCar(state.romFiles, state.romMetadata, state.ecuInfo?.vin)
    }

    CockpitCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader(title = "ECU Read & Flash")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusPill("WRX / FXT / Levorg R&W", RayColors.Blue, RayColors.BlueDim)
                StatusPill("13–20 BRZ/86 R&W", RayColors.Blue, RayColors.BlueDim)
                StatusPill("USB for Flash", RayColors.Amber, RayColors.AmberDim)
            }
            Text(
                "Read a ROM backup or flash a tune over USB (OBDX Pro VX or Tactrix OpenPort) on 15–21 WRX, 14–18 Forester XT, 15–20 Levorg, and 13–20 BRZ / FR-S / 86.",
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.TextSecondary,
            )
            when {
                b.busy -> {
                    Text(
                        "${b.label ?: "Reading"}… ${(b.progress.coerceIn(0.0, 1.0) * 100).toInt()}%" +
                            (b.eta?.let { " · $it" } ?: ""),
                        style = TabularStyle.copy(fontWeight = FontWeight.Bold),
                        color = RayColors.Blue,
                    )
                    LinearProgressIndicator(progress = { b.progress.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text(
                        if (state.transport == com.raytunes.TransportChoice.Bluetooth) {
                            "Keep the engine off, stay near the car with Bluetooth connected, and keep this screen open."
                        } else {
                            "Keep the engine off, the cable plugged in and this screen open."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = RayColors.Amber,
                    )
                    OutlinedButton(onClick = { vm.cancelBackup() }) { Text("Cancel") }
                }
                w.busy -> Unit
                state.canReadRom -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { confirmStart = true }, enabled = !b.busy && !w.busy) { Text("Read ROM", fontWeight = FontWeight.Bold) }
                        if (state.canWriteRom) {
                            OutlinedButton(onClick = { pickWriteFile = true }, enabled = !b.busy && !w.busy && state.romFiles.isNotEmpty()) {
                                Text("Write ROM")
                            }
                        }
                    }
                    if (!state.canWriteRom) {
                        Text(
                            "Connect over wired USB (OBDX Pro VX or OpenPort) to enable Write ROM.",
                            style = MaterialTheme.typography.bodySmall,
                            color = RayColors.TextMuted,
                        )
                    }
                }
                else -> Text(
                    when {
                        state.connection != ConnectionState.Connected -> "Connect to the car with a wired cable or OBDX Pro VX first (Connect tab)."
                        state.ecuInfo?.vehicle?.platform == com.raytunes.vehicle.Platform.WRX_VB ->
                            "This 2022+ car's calibration isn't recognised yet, so its ROM can't be backed up."
                        state.ecuInfo?.isSubaruEcu != true && state.ecuInfo?.vehicle?.platform != com.raytunes.vehicle.Platform.BRZ_GEN1 -> "ROM backup only works on Subarus."
                        else -> "ROM backup needs a wired cable or an OBDX Pro VX. A plain Bluetooth adapter can't read the ROM."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextMuted,
                )
            }
            b.message?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (b.ok == false) RayColors.Red else RayColors.Green,
                )
            }
            val just = b.file
            if (!b.busy && just != null && just.exists()) {
                Button(onClick = { shareRom(context, just) }) { Text("Share this ROM") }
            }

            if (w.busy) {
                Text(
                    "${w.label ?: "Writing"}… ${(w.progress.coerceIn(0.0, 1.0) * 100).toInt()}%" +
                        (w.eta?.let { " · $it" } ?: ""),
                    style = TabularStyle.copy(fontWeight = FontWeight.Bold),
                    color = RayColors.Amber,
                )
                LinearProgressIndicator(progress = { w.progress.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text(
                    "Keep the engine off, the cable plugged in and this screen open. Don't unplug.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.Red,
                )
                OutlinedButton(onClick = { vm.cancelWrite() }) { Text("Cancel") }
            }
            w.message?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = if (w.ok == false) RayColors.Red else RayColors.Green)
            }

            if (!b.busy && !w.busy) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "Have a .bin tune from your tuner?",
                        style = MaterialTheme.typography.bodySmall,
                        color = RayColors.TextMuted,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    OutlinedButton(onClick = { importRomPicker.launch(arrayOf("*/*")) }) {
                        Text("Import Tune")
                    }
                }
            }
            state.romImportMessage?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (state.romImportOk) {
                        true -> RayColors.Green
                        false -> RayColors.Red
                        null -> RayColors.TextSecondary
                    },
                )
            }

            if (EngineFlasher.WRITE_ENABLED && state.romFiles.isNotEmpty() && !b.busy && !w.busy) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "Need to recover a failed flash?",
                        style = MaterialTheme.typography.bodySmall,
                        color = RayColors.TextMuted,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    OutlinedButton(
                        onClick = { pickRecoveryFile = true },
                        border = BorderStroke(1.dp, RayColors.Amber),
                    ) {
                        Text("Recovery Flash", color = RayColors.Amber)
                    }
                }
            }

            if (state.romFiles.isNotEmpty()) {
                HorizontalDivider(color = RayColors.BorderSubtle, modifier = Modifier.padding(top = 4.dp))
                SectionHeader(title = "Saved ROMs (${state.romFiles.size})")
                var remaining = if (showAll) Int.MAX_VALUE else 5
                carGroups.forEach { group ->
                    if (remaining <= 0) return@forEach
                    val groupFiles = group.files.take(remaining)
                    remaining -= groupFiles.size
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            group.title,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (group.isCurrentCar) RayColors.Green else RayColors.TextSecondary,
                        )
                        if (group.isCurrentCar) {
                            StatusPill("THIS CAR", RayColors.Green, RayColors.GreenDim)
                        }
                    }
                    groupFiles.forEach { f ->
                        val meta = state.romMetadata[f.name]
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (!meta?.label.isNullOrBlank()) {
                                    StatusPill(meta!!.label, RayColors.Blue, RayColors.BlueDim)
                                }
                                Text(f.name, style = TabularStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = RayColors.TextPrimary)
                                if (!meta?.notes.isNullOrBlank()) {
                                    Text(meta!!.notes, style = MaterialTheme.typography.bodySmall, color = RayColors.TextSecondary)
                                }
                                Text(
                                    "${f.length() / 1024} KB · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(f.lastModified())),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = RayColors.TextMuted,
                                )
                            }
                            IconButton(onClick = { editMetaFile = f }) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit label & notes", tint = RayColors.TextSecondary)
                            }
                            IconButton(onClick = { shareRom(context, f) }) { Icon(Icons.Default.Share, contentDescription = "Share", tint = RayColors.TextSecondary) }
                            IconButton(onClick = { confirmDelete = f }, enabled = !b.busy && !w.busy) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete", tint = RayColors.TextMuted)
                            }
                        }
                    }
                }
                if (state.romFiles.size > 5) {
                    TextButton(onClick = { showAll = !showAll }) {
                        Text(if (showAll) "Show fewer" else "Show all ${state.romFiles.size}")
                    }
                }
            }
        }
    }

    if (confirmStart) {
        val is2022PlusRead = state.ecuInfo?.vehicle?.platform == com.raytunes.vehicle.Platform.WRX_VB
        AlertDialog(
            onDismissRequest = { confirmStart = false },
            title = { Text("Read ROM: before you start") },
            text = {
                Text(
                    (if (is2022PlusRead) {
                        "This 2022+ car's ROM read goes over its own UDS flash services directly (central gateway " +
                            "unlock, then SecurityAccess, then a plain memory read) — a path built from another tool's " +
                            "source notes and never tried by RayTuned on real hardware, not even a bench one yet. " +
                            "It's read-only (nothing on the ECU changes either way), but if it stalls or the ECU " +
                            "refuses partway through, that's expected right now, not a sign something's broken.\n\n"
                    } else "") +
                        "1. Engine OFF, ignition ON (don't start it).\n" +
                        "2. Turn off lights, fans and the radio; a battery charger helps.\n" +
                        "3. Phone charged or on a charger, and keep this screen open.\n" +
                        "4. Don't unplug the cable until it says it's done.\n\n" +
                        "It reads the ROM in a single pass and verifies its built-in checksum and header markers " +
                        "(falling back to a second pass if the checksum or layout isn't recognised). " +
                        "Live data pauses while it reads. Nothing on the car is changed.",
                )
            },
            confirmButton = { TextButton(onClick = { confirmStart = false; askToShowProgress(); vm.backupRom() }) { Text("Start reading") } },
            dismissButton = { TextButton(onClick = { confirmStart = false }) { Text("Cancel") } },
        )
    }

    confirmDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this ROM?") },
            text = { Text("${f.name} will be deleted from the phone. Copies you've shared aren't touched. This can't be undone.") },
            confirmButton = { TextButton(onClick = { vm.deleteRom(f); confirmDelete = null }) { Text("Delete", color = RayColors.Red) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }

    editMetaFile?.let { f ->
        val existing = state.romMetadata[f.name] ?: RomMetadata()
        var labelText by remember(f) { mutableStateOf(existing.label) }
        var notesText by remember(f) { mutableStateOf(existing.notes) }
        AlertDialog(
            onDismissRequest = { editMetaFile = null },
            title = { Text("Label & Notes") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(f.name, style = TabularStyle.copy(fontSize = 11.sp), color = RayColors.TextMuted)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        RomMetadataStore.PRESET_LABELS.forEach { preset ->
                            FilterChip(
                                selected = labelText.equals(preset, ignoreCase = true),
                                onClick = { labelText = preset },
                                label = { Text(preset, fontSize = 11.sp) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = labelText,
                        onValueChange = { labelText = it },
                        label = { Text("Label (e.g. Stock Backup, Stage 1 93oct)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = notesText,
                        onValueChange = { notesText = it },
                        label = { Text("Notes (mods, fuel, revision…)") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Saved separately — the .bin ROM file itself is never modified.",
                        style = MaterialTheme.typography.bodySmall,
                        color = RayColors.TextMuted,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.updateRomMeta(f, labelText, notesText)
                    editMetaFile = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editMetaFile = null }) { Text("Cancel") } },
        )
    }

    if (pickWriteFile) {
        AlertDialog(
            onDismissRequest = { pickWriteFile = false },
            title = { Text("Write ROM: pick a file") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    carGroups.forEach { group ->
                        Text(
                            group.title + if (group.isCurrentCar) " (THIS CAR)" else "",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (group.isCurrentCar) RayColors.Green else RayColors.TextMuted,
                        )
                        group.files.forEach { f ->
                            val lbl = state.romMetadata[f.name]?.label?.takeIf { it.isNotBlank() }
                            TextButton(onClick = { pickWriteFile = false; confirmWriteFile = f }) {
                                Text(
                                    if (lbl != null) "[$lbl] ${f.name}" else f.name,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pickWriteFile = false }) { Text("Cancel") } },
        )
    }

    confirmWriteFile?.let { f ->
        LaunchedEffect(f) { vm.refreshPreflightVoltage() }
        val is2022Plus = state.ecuInfo?.vehicle?.platform == com.raytunes.vehicle.Platform.WRX_VB
        val meta = state.romMetadata[f.name]
        val connectedVin = state.ecuInfo?.vin?.trim()?.uppercase()
        val romVin = meta?.vin?.trim()?.uppercase()
        val vinMismatch = connectedVin != null && romVin != null && connectedVin != romVin
        AlertDialog(
            onDismissRequest = { confirmWriteFile = null },
            title = { Text("Write ${meta?.label?.takeIf { it.isNotBlank() } ?: f.name}") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BatteryVoltageBanner(state.preflightVolts)
                    if (vinMismatch) {
                        VinMismatchBanner(meta?.vehicleName, romVin)
                    }
                    Text(
                        (if (is2022Plus) {
                            "This writes over this ECU's own UDS flash services directly (no kernel): a central gateway " +
                                "unlock, then SecurityAccess, then encrypted block transfer — a path built from another " +
                                "tool's source notes and never tried by RayTuned on real hardware, not even a bench one yet.\n\n" +
                                "1. This MUST be a bench ECU, not a car on the road.\n" +
                                "2. It checks the ECU's live calibration ID matches the file's before writing, and refuses " +
                                "if it doesn't — but the gateway's unlock key, the engine's security keys and the write " +
                                "sequence are all unconfirmed against real hardware.\n"
                        } else {
                            "File: ${f.name}\n\n" +
                                "1. Keep the engine OFF (ignition ON), USB cable plugged in, and this screen open until done.\n" +
                                "2. Before erasing anything, RayTuned verifies the engine is off, checks supply voltage (refuses under 12.0 V), " +
                                "and verifies a saved backup of this car exists on the phone.\n" +
                                "3. Each 256-byte block is verified, followed by the ECU's hardware checksum (0x0202). Cycle ignition OFF and ON afterwards."
                        }),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { askToShowProgress(); vm.writeRom(f); confirmWriteFile = null }) { Text("Write ROM", color = RayColors.Red) } },
            dismissButton = { TextButton(onClick = { confirmWriteFile = null }) { Text("Cancel") } },
        )
    }

    if (pickRecoveryFile) {
        AlertDialog(
            onDismissRequest = { pickRecoveryFile = false },
            title = { Text("Recovery Flash: pick your stock ROM") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Use only if a previous flash failed and the car won't start or connect over OBD-II. " +
                            "Plug in your OBDX Pro VX or OpenPort over USB, turn ignition ON (engine OFF), and select your saved stock ROM.",
                        style = MaterialTheme.typography.bodySmall,
                        color = RayColors.TextSecondary,
                    )
                    HorizontalDivider(color = RayColors.BorderSubtle)
                    carGroups.forEach { group ->
                        Text(
                            group.title + if (group.isCurrentCar) " (THIS CAR)" else "",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (group.isCurrentCar) RayColors.Green else RayColors.TextMuted,
                        )
                        group.files.forEach { f ->
                            val lbl = state.romMetadata[f.name]?.label?.takeIf { it.isNotBlank() }
                            TextButton(onClick = { pickRecoveryFile = false; confirmRecoveryFile = f }) {
                                Text(
                                    if (lbl != null) "[$lbl] ${f.name}" else f.name,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pickRecoveryFile = false }) { Text("Cancel") } },
        )
    }

    confirmRecoveryFile?.let { f ->
        LaunchedEffect(f) { vm.refreshPreflightVoltage() }
        val meta = state.romMetadata[f.name]
        val connectedVin = state.ecuInfo?.vin?.trim()?.uppercase()
        val romVin = meta?.vin?.trim()?.uppercase()
        val vinMismatch = connectedVin != null && romVin != null && connectedVin != romVin
        AlertDialog(
            onDismissRequest = { confirmRecoveryFile = null },
            title = { Text("Recovery Flash: ${meta?.label?.takeIf { it.isNotBlank() } ?: f.name}") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BatteryVoltageBanner(state.preflightVolts)
                    if (vinMismatch) {
                        VinMismatchBanner(meta?.vehicleName, romVin)
                    }
                    Text(
                        "This connects directly over USB (OBDX Pro VX in native DVI mode or Tactrix OpenPort) without OBD-II and checks if the ECU is waiting in its onboard recovery kernel (WRX/FXT: 0x34 -> 74 20; BRZ/86: 10 5F -> 50 5F).\n\n" +
                            "1. If the ECU is NOT in boot-loop recovery mode, nothing is erased or written.\n" +
                            "2. Make sure ignition is ON (engine OFF), a battery charger is connected, and the USB cable stays plugged in.\n" +
                            "3. Keep this screen open until the ECU's hardware checksum (0x0202) verifies the recovery flash, then follow the key-cycle prompt.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { askToShowProgress(); vm.recoverRom(f); confirmRecoveryFile = null }) {
                    Text("Start Recovery Flash", color = RayColors.Amber)
                }
            },
            dismissButton = { TextButton(onClick = { confirmRecoveryFile = null }) { Text("Cancel") } },
        )
    }

    if (w.showKeyCycleDialog) {
        AlertDialog(
            onDismissRequest = { /* require explicit Done tap so key-cycle instructions aren't missed */ },
            title = {
                Text(
                    "Flash Complete — Cycle Ignition",
                    color = RayColors.Green,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Your ROM write finished and passed the ECU's checksum check. Follow these steps before starting the engine:",
                        style = MaterialTheme.typography.bodySmall,
                        color = RayColors.TextPrimary,
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = RayColors.CardElevated,
                        border = BorderStroke(1.dp, RayColors.Green.copy(alpha = 0.5f)),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("1. Turn the ignition key OFF.", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text("2. Turn the ignition back ON (engine OFF) and wait 10 seconds so the ECU can initialize and recalibrate the barometric sensor.", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text("3. Turn the ignition OFF — then you're good to start the car!", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { vm.dismissFlashCompleteDialog() }) {
                    Text("Done", fontWeight = FontWeight.Bold)
                }
            },
        )
    }
}

@Composable
private fun BatteryVoltageBanner(volts: Double?) {
    val style = when {
        volts == null -> VoltageBannerStyle(
            RayColors.CardElevated,
            RayColors.BorderSubtle,
            RayColors.TextSecondary,
            "Battery: reading unavailable — connect a battery charger (≥ %.1f V) before flashing.".format(Locale.US, WritePreflight.MIN_VOLTS),
        )
        volts < 11.5 -> VoltageBannerStyle(
            RayColors.RedDim,
            RayColors.Red.copy(alpha = 0.7f),
            RayColors.Red,
            "Battery: %.2f V — TOO LOW! Connect a battery tender now to avoid bricking the ECU.".format(Locale.US, volts),
        )
        volts < WritePreflight.MIN_VOLTS -> VoltageBannerStyle(
            RayColors.AmberDim,
            RayColors.Amber.copy(alpha = 0.7f),
            RayColors.Amber,
            "Battery: %.2f V — Below %.1f V! Connect a battery charger before flashing.".format(Locale.US, volts, WritePreflight.MIN_VOLTS),
        )
        else -> VoltageBannerStyle(
            RayColors.GreenDim,
            RayColors.Green.copy(alpha = 0.6f),
            RayColors.Green,
            "Battery: %.2f V — OK for flashing (≥ %.1f V).".format(Locale.US, volts, WritePreflight.MIN_VOLTS),
        )
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = style.bg,
        border = BorderStroke(1.dp, style.border),
    ) {
        Text(
            style.msg,
            modifier = Modifier.padding(10.dp),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = style.textColor,
        )
    }
}

@Composable
private fun VinMismatchBanner(vehicleName: String?, romVin: String?) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = RayColors.RedDim,
        border = BorderStroke(1.dp, RayColors.Red.copy(alpha = 0.75f)),
    ) {
        Text(
            "WARNING: This ROM was backed up from a different car (${vehicleName ?: "Unknown"} · …${romVin?.takeLast(6).orEmpty()}). " +
                "Flashing a ROM from another vehicle can brick your ECU!",
            modifier = Modifier.padding(10.dp),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Bold,
            color = RayColors.Red,
        )
    }
}

private data class VoltageBannerStyle(
    val bg: androidx.compose.ui.graphics.Color,
    val border: androidx.compose.ui.graphics.Color,
    val textColor: androidx.compose.ui.graphics.Color,
    val msg: String,
)

/** Sends the ROM file to a computer (Quick Share, Drive, email...). ROMs hold no VIN. */
private fun shareRom(context: Context, rom: File) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", rom)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "application/octet-stream"
        putExtra(Intent.EXTRA_SUBJECT, "RayTuned ROM backup ${rom.nameWithoutExtension}")
        putExtra(Intent.EXTRA_TEXT, "Open it in the RayTuned web tune editor: Open ROM.")
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Send ROM to your computer"))
}
