package com.raytunes.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.core.content.FileProvider
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.UiState
import com.raytunes.diagnostics.DiagnosticReport
import com.raytunes.diagnostics.Dtc
import java.io.File

@Composable
fun CodesScreen(state: UiState, vm: MainViewModel, onGoToConnect: () -> Unit = {}) {
    val context = LocalContext.current
    var confirmClear by remember { mutableStateOf(false) }

    if (state.connection != ConnectionState.Connected) {
        NotConnectedView(
            title = "Diagnostics Offline",
            message = "Connect to your Subaru to scan trouble codes and emissions monitors.",
            onGoToConnect = onGoToConnect,
        )
        return
    }

    val report = state.diagnostics
    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Hero MIL / Action card
        if (report == null) {
            CockpitCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader(
                        title = "Diagnostics",
                        subtitle = "Scan the check engine light, stored/pending/permanent DTCs, freeze frame, and emissions monitors.",
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = { vm.readCodes() }, enabled = !state.codesBusy) {
                            Text("Check codes", fontWeight = FontWeight.Bold)
                        }
                        if (state.codesBusy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                    }
                    state.codesMessage?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = RayColors.Amber)
                    }
                }
            }
            return@Column
        }

        LightHeroCard(
            report = report,
            busy = state.codesBusy,
            message = state.codesMessage,
            onCheck = { vm.readCodes() },
            onClear = { confirmClear = true },
            onShare = { vm.currentReportFile()?.let { shareReport(context, it) } },
        )

        CodeSection("Stored codes", "Confirmed faults that illuminated the check engine light.", report.stored, severityRed = true)
        CodeSection("Pending codes", "Seen once, not confirmed yet — early warning.", report.pending, severityRed = false)
        CodeSection("Permanent codes", "Cleared automatically by the ECU once the fault is resolved.", report.permanent, severityRed = false)

        report.freezeFrame?.let { ff ->
            CockpitCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeader(
                        title = "Freeze frame",
                        subtitle = "Engine snapshot when ${ff.causedBy ?: "the fault"} was set.",
                    )
                    HorizontalDivider(color = RayColors.BorderSubtle)
                    ff.values.forEach { (p, v) ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                p.name,
                                style = MaterialTheme.typography.bodySmall,
                                color = RayColors.TextSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "${p.format(v)} ${p.unit}".trim(),
                                style = TabularStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = RayColors.TextPrimary,
                            )
                        }
                    }
                }
            }
        }

        // Emissions readiness card
        CockpitCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val done = report.monitors.count { it.complete }
                val total = report.monitors.size
                val allReady = total > 0 && done == total
                SectionHeader(
                    title = "Emissions readiness",
                    subtitle = "Self-tests required to pass an emissions inspection.",
                    trailing = {
                        StatusPill(
                            text = "$done / $total Ready",
                            color = if (allReady) RayColors.Green else RayColors.Amber,
                            bgColor = if (allReady) RayColors.GreenDim else RayColors.AmberDim,
                            dot = true,
                        )
                    },
                )
                HorizontalDivider(color = RayColors.BorderSubtle)
                report.monitors.forEach { m ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            m.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = RayColors.TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        StatusPill(
                            text = if (m.complete) "READY" else "NOT READY",
                            color = if (m.complete) RayColors.Green else RayColors.Amber,
                            bgColor = if (m.complete) RayColors.GreenDim else RayColors.AmberDim,
                        )
                    }
                }
            }
        }
    }

    if (confirmClear && report != null) {
        val count = report.stored.size + report.pending.size
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear $count code(s)?") },
            text = {
                Text(
                    "This turns off the check engine light but does NOT fix the cause. If the problem is still " +
                        "there, the light will come back.\n\n" +
                        "It also resets the emissions readiness tests. The car will fail an emissions " +
                        "inspection until it has been driven normally for a while (often 50–100+ miles).\n\n" +
                        "A copy of the codes is saved first. Best done with the engine off and ignition ON.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    vm.clearCodes()
                }) { Text("Clear codes", color = RayColors.Red) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun LightHeroCard(
    report: DiagnosticReport,
    busy: Boolean,
    message: String?,
    onCheck: () -> Unit,
    onClear: () -> Unit,
    onShare: () -> Unit,
) {
    val on = report.milOn
    val accent = if (on) RayColors.Red else RayColors.Green
    val accentBg = if (on) RayColors.RedDim else RayColors.GreenDim
    CockpitCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = accent.copy(alpha = 0.55f),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusPill(
                    text = if (on) "MIL ON" else "MIL OFF",
                    color = accent,
                    bgColor = accentBg,
                    dot = true,
                )
                StatusPill(
                    text = "${report.stored.size} stored · ${report.pending.size} pending · ${report.permanent.size} perm",
                    color = RayColors.TextSecondary,
                    bgColor = RayColors.CardElevated,
                )
            }
            Text(
                if (on) "Check engine light is ON" else "Check engine light is OFF",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = accent,
            )
            Text(
                "${report.storedCount} code(s) reported by the ECU",
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.TextSecondary,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = onCheck, enabled = !busy) {
                    Text("Check again", fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = onClear,
                    enabled = !busy && report.hasAnything,
                ) { Text("Clear codes") }
                Spacer(Modifier.weight(1f))
                if (busy) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                } else {
                    TextButton(onClick = onShare) { Text("Share") }
                }
            }
            message?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodySmall, color = RayColors.Amber)
            }
        }
    }
}

@Composable
private fun CodeSection(title: String, hint: String, codes: List<Dtc>, severityRed: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionHeader(
            title = title,
            subtitle = hint,
            trailing = {
                StatusPill(
                    text = if (codes.isEmpty()) "CLEAR" else "${codes.size}",
                    color = when {
                        codes.isEmpty() -> RayColors.Green
                        severityRed -> RayColors.Red
                        else -> RayColors.Amber
                    },
                    bgColor = when {
                        codes.isEmpty() -> RayColors.GreenDim
                        severityRed -> RayColors.RedDim
                        else -> RayColors.AmberDim
                    },
                )
            },
        )
        codes.forEach { dtc ->
            val pillColor = if (severityRed) RayColors.Red else RayColors.Amber
            val pillBg = if (severityRed) RayColors.RedDim else RayColors.AmberDim
            CockpitCard(
                modifier = Modifier.fillMaxWidth(),
                borderColor = pillColor.copy(alpha = 0.4f),
            ) {
                Row(
                    Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    StatusPill(text = dtc.code, color = pillColor, bgColor = pillBg)
                    Text(
                        dtc.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = RayColors.TextPrimary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private fun shareReport(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share report"))
}
