package com.raytunes.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.UiState
import com.raytunes.logging.LogShare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogsScreen(
    state: UiState,
    vm: MainViewModel,
    onGoToConnect: () -> Unit = {},
    onOpenDyno: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingDelete by remember { mutableStateOf<File?>(null) }
    var chartFile by remember { mutableStateOf<File?>(null) }
    var checkFile by remember { mutableStateOf<File?>(null) }

    chartFile?.let { f ->
        LogChartScreen(f, onBack = { chartFile = null })
        return
    }
    checkFile?.let { f ->
        LogCheckScreen(f, onBack = { checkFile = null }, onChart = { checkFile = null; chartFile = f })
        return
    }

    Column(Modifier.fillMaxSize()) {
        // Top bar: Saved Logs title + Log action
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Saved Logs",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = RayColors.TextPrimary,
                modifier = Modifier.weight(1f),
            )
            LogButton(state, vm)
        }

        // Live recording status card when active
        if (state.logging) {
            CockpitCard(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                borderColor = RayColors.Red.copy(alpha = 0.6f),
                containerColor = RayColors.RedDim,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusPill("REC", RayColors.Red, RayColors.Bg, dot = true)
                    Text(
                        text = state.loggingFile ?: "Recording…",
                        style = TabularStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = RayColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = String.format(Locale.US, "%,d pts", state.samplesLogged),
                        style = TabularStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                        color = RayColors.Red,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        SavedLogsList(
            files = state.logFiles,
            onChart = { chartFile = it },
            onCheck = { checkFile = it },
            onDyno = { file ->
                scope.launch {
                    withContext(Dispatchers.IO) { vm.dyno.importFromCsvFile(file) }
                    onOpenDyno()
                }
            },
            onShare = { file -> shareLog(context, file, vm.logger.metaFor(file)) },
            onDelete = { pendingDelete = it },
        )
    }

    pendingDelete?.let { file ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete log?") },
            text = { Text("${file.name} will be permanently deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteLog(file)
                    pendingDelete = null
                }) { Text("Delete", color = RayColors.Red) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SavedLogsList(
    files: List<File>,
    onChart: (File) -> Unit,
    onCheck: (File) -> Unit,
    onDyno: (File) -> Unit,
    onShare: (File) -> Unit,
    onDelete: (File) -> Unit,
) {
    val context = LocalContext.current
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
    ) {
        if (files.isEmpty()) {
            item {
                CockpitCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.fillMaxWidth().padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "No logs recorded yet",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = RayColors.TextPrimary,
                        )
                        Text(
                            "Start logging from the Live tab or tap Start log above to record a CSV log.",
                            style = MaterialTheme.typography.bodySmall,
                            color = RayColors.TextSecondary,
                        )
                    }
                }
            }
            return@LazyColumn
        }

        item {
            SectionHeader(title = "Saved logs (${files.size})")
        }

        items(files, key = { "file-${it.name}" }) { file ->
            CockpitCard(
                modifier = Modifier.fillMaxWidth(),
                onClick = { onChart(file) },
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = file.name,
                                style = TabularStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                color = RayColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                                    .format(Date(file.lastModified())),
                                style = MaterialTheme.typography.bodySmall,
                                color = RayColors.TextMuted,
                            )
                        }
                        StatusPill(
                            text = Formatter.formatShortFileSize(context, file.length()),
                            color = RayColors.TextSecondary,
                            bgColor = RayColors.CardElevated,
                        )
                    }

                    HorizontalDivider(color = RayColors.BorderSubtle)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = { onChart(file) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = RayColors.BlueDim,
                                contentColor = RayColors.Blue,
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp),
                        ) { Text("Chart", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }

                        OutlinedButton(
                            onClick = { onCheck(file) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp),
                        ) { Text("Check", fontSize = 12.sp) }

                        OutlinedButton(
                            onClick = { onDyno(file) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp),
                        ) { Text("Dyno", fontSize = 12.sp, color = RayColors.Amber, fontWeight = FontWeight.SemiBold) }

                        Spacer(Modifier.weight(1f))

                        IconButton(onClick = { onShare(file) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Filled.Share, contentDescription = "Share", tint = RayColors.TextSecondary, modifier = Modifier.size(19.dp))
                        }
                        IconButton(onClick = { onDelete(file) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = RayColors.TextMuted, modifier = Modifier.size(19.dp))
                        }
                    }
                }
            }
        }
    }
}

/**
 * Sends the log to a computer (Quick Share, Drive, email...) for the web tune editor, which traces it over the
 * maps. The .meta.json goes as a copy without the VIN: the editor only needs the ROM ID and columns.
 */
private fun shareLog(context: Context, csv: File, meta: File) {
    val authority = context.packageName + ".fileprovider"
    val uris = arrayListOf<Uri>(FileProvider.getUriForFile(context, authority, csv))
    if (meta.exists()) {
        val copy = File(File(csv.parentFile, "share").apply { mkdirs() }, meta.name)
        copy.writeText(LogShare.withoutVin(meta.readText()))
        uris += FileProvider.getUriForFile(context, authority, copy)
    }
    val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = "text/*"
        putExtra(Intent.EXTRA_SUBJECT, "RayTuned log ${csv.nameWithoutExtension}")
        putExtra(Intent.EXTRA_TEXT, "Open it in the RayTuned web tune editor: Car & logs, then Open a log.")
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Send log to your computer"))
}
