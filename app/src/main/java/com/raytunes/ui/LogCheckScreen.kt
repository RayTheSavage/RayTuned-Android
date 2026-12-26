package com.raytunes.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.raytunes.logging.LogCheck
import com.raytunes.logging.LogReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Results of the log check for one saved log. */
@Composable
fun LogCheckScreen(file: File, onBack: () -> Unit, onChart: () -> Unit) {
    BackHandler(onBack = onBack)
    var report by remember(file) { mutableStateOf<Result<LogCheck.Report>?>(null) }
    LaunchedEffect(file) {
        report = withContext(Dispatchers.IO) { runCatching { LogCheck.check(LogReader.read(file)) } }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Log check", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = onChart) { Text("Chart") }
            TextButton(onClick = onBack) { Text("Back") }
        }
        Text(file.name, style = MaterialTheme.typography.bodySmall)

        val r = report
        when {
            r == null -> Text("Checking…", modifier = Modifier.padding(top = 16.dp))
            r.isFailure -> Text("Couldn't read this log: ${r.exceptionOrNull()?.message}", color = MaterialTheme.colorScheme.error)
            else -> Results(r.getOrThrow())
        }
    }
}

private fun color(level: LogCheck.Level): Color = when (level) {
    LogCheck.Level.Danger -> Color(0xFFD84B3C)
    LogCheck.Level.Warning -> Color(0xFFE0A030)
    LogCheck.Level.Note -> Color(0xFF6FA8DC)
    LogCheck.Level.Ok -> Color(0xFF66BB6A)
}

private fun mark(level: LogCheck.Level): String = when (level) {
    LogCheck.Level.Danger -> "✗"
    LogCheck.Level.Warning -> "!"
    LogCheck.Level.Note -> "i"
    LogCheck.Level.Ok -> "✓"
}

@Composable
private fun Results(report: LogCheck.Report) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
        item {
            val (headline, sub) = when (report.worst) {
                LogCheck.Level.Danger -> "Stop and fix before driving hard" to "At least one problem could damage the engine."
                LogCheck.Level.Warning -> "Worth a look" to "Nothing critical, but some things to keep an eye on."
                else -> "Looks good" to "Nothing to worry about in what was logged."
            }
            Text(headline, style = MaterialTheme.typography.headlineSmall, color = color(report.worst), fontWeight = FontWeight.SemiBold)
            Text(sub, style = MaterialTheme.typography.bodyMedium)
            Text(report.summary.joinToString("  ·  "), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        }
        items(report.findings) { finding ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = color(finding.level).copy(alpha = 0.16f))) {
                Row(Modifier.padding(12.dp)) {
                    Text(
                        mark(finding.level),
                        color = color(finding.level),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(end = 10.dp),
                    )
                    Column {
                        Text(finding.title, style = MaterialTheme.typography.titleSmall)
                        Text(finding.detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if (report.skipped.isNotEmpty()) {
            item {
                Text("Not checked (not in this log)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                report.skipped.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
            }
        }
        item {
            Text(
                "Warning levels are RayTuned's street-safe limits for the FA20DIT (knock worse than ${LogCheck.KNOCK_DANGER_DEG}°, " +
                    "leaner than ${LogCheck.LEAN_WARN_AFR}:1 under load, boost ${LogCheck.OVERSHOOT_WARN_PSI} psi over target). " +
                    "They point at what to look at; they don't replace reading the log.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        }
    }
}
