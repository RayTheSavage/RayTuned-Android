package com.raytunes.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.UiState
import com.raytunes.definitions.TableView

/**
 * Read-only table viewer: open a ROM backup (or any ROM file), then browse every table in its
 * imported definition. Nothing here changes a ROM.
 */
@Composable
fun TableViewerScreen(state: UiState, vm: MainViewModel, onClose: () -> Unit) {
    val viewer = state.viewer
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmCloseWithEdits by remember { mutableStateOf(false) }

    fun closeOrBack() {
        when {
            selected != null -> selected = null
            viewer.pendingChanges > 0 -> confirmCloseWithEdits = true
            viewer.tables.isNotEmpty() || viewer.message != null -> vm.viewerClose()
            else -> onClose()
        }
    }

    BackHandler { closeOrBack() }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Table viewer", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = ::closeOrBack) { Text(if (selected == null && viewer.tables.isEmpty() && viewer.message == null) "Close" else "Back") }
        }
        Text(
            "Browsing a table only reads it. A few switches (like DTC enable bits) can be changed, but only in memory " +
                "until you save an edited ROM below — nothing here talks to the car.",
            style = MaterialTheme.typography.bodySmall,
        )

        if (viewer.pendingChanges > 0) {
            Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${viewer.pendingChanges} change(s) not saved yet", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { vm.viewerSaveEdited() }) { Text("Save as new ROM") }
                        OutlinedButton(onClick = { vm.viewerDiscardEdits() }) { Text("Discard") }
                    }
                }
            }
        }
        viewer.editMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

        val name = selected
        when {
            viewer.busy -> Text("Opening ${viewer.romName}…", modifier = Modifier.padding(top = 16.dp))
            name != null -> TableDetail(state, vm, name, viewer.editVersion)
            viewer.tables.isNotEmpty() -> TableList(viewer.romName, viewer.definition, viewer.tables) { selected = it }
            else -> RomPicker(vm, viewer.message)
        }
    }

    if (confirmCloseWithEdits) {
        AlertDialog(
            onDismissRequest = { confirmCloseWithEdits = false },
            title = { Text("Discard ${viewer.pendingChanges} unsaved change(s)?") },
            text = { Text("Closing now loses the switch edits you made. Save them as a new ROM first if you want to keep them.") },
            confirmButton = {
                TextButton(onClick = { confirmCloseWithEdits = false; vm.viewerClose() }) { Text("Discard and close") }
            },
            dismissButton = { TextButton(onClick = { confirmCloseWithEdits = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun RomPicker(vm: MainViewModel, message: String?) {
    val choices by androidx.compose.runtime.produceState<List<com.raytunes.RomChoice>?>(null) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.romChoices() }
    }
    val files = choices.orEmpty()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) vm.viewerOpenUri(uri)
    }
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text(
            "Pick a ROM. RayTuned matches it to your imported definitions, so import the definition for that ROM first.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Open a ROM file…") }
        Text("Your backups", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        when {
            choices == null -> Text("Checking your backups…", style = MaterialTheme.typography.bodySmall)
            files.isEmpty() -> Text("No backups yet. Back up a ROM on the Tune tab first.", style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(files, key = { it.file.name }) { c ->
                Card(
                    Modifier.fillMaxWidth().clickable(enabled = c.hasDefinition) { vm.viewerOpenFile(c.file) }
                        .then(if (c.hasDefinition) Modifier else Modifier.alpha(0.45f)),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(c.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${c.file.length() / 1024} KB · ${c.note}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun TableList(romName: String?, definition: String?, tables: List<Pair<String, String>>, onPick: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var importantOnly by rememberSaveable { mutableStateOf(true) }
    val base = if (importantOnly) tables.filter { com.raytunes.definitions.ImportantTables.isImportant(it.first) } else tables
    val shown = if (query.isBlank()) base else base.filter { it.second.contains(query.trim(), ignoreCase = true) }
    val groups = shown.groupBy { it.first }

    Column(Modifier.padding(top = 8.dp)) {
        Text("${romName.orEmpty()}  ·  ${definition.orEmpty()}", style = MaterialTheme.typography.labelMedium)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text(
                if (importantOnly) "Showing ${base.size} tuning tables of ${tables.size} total" else "Showing all ${tables.size} tables",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { importantOnly = !importantOnly }) { Text(if (importantOnly) "Show all" else "Tuning tables only") }
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search ${base.size} tables") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        )
        LazyColumn {
            if (query.isNotBlank()) {
                itemsIndexed(shown, key = { idx, item -> "q-$idx-${item.first}-${item.second}" }) { _, (_, n) -> TableRow(n) { onPick(n) } }
            } else {
                groups.forEach { (category, list) ->
                    item(key = "c-$category") {
                        Row(
                            Modifier.fillMaxWidth().clickable { open = if (open == category) null else category }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(category, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            Text("${list.size}  ${if (open == category) "▲" else "▼"}", style = MaterialTheme.typography.labelMedium)
                        }
                        HorizontalDivider()
                    }
                    if (open == category) {
                        itemsIndexed(list, key = { idx, item -> "t-$idx-$category-${item.second}" }) { _, (_, n) -> TableRow(n) { onPick(n) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun TableRow(name: String, onClick: () -> Unit) {
    Text(
        name,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
    )
}

/** The live value matching an axis's name ("Engine Speed", "Engine Load"...), or null if not connected or not logged. */
private fun liveValueFor(state: UiState, axisName: String): Double? {
    if (state.connection != ConnectionState.Connected) return null
    // A static axis sometimes bakes its units into the name ("Engine Speed (RPM)"); strip that before matching.
    val name = axisName.substringBefore('(').trim()
    val p = state.available.firstOrNull { it.name.equals(name, ignoreCase = true) && it.id in state.live }
        ?: state.available.firstOrNull { it.name.equals(name, ignoreCase = true) }
        ?: return null
    return state.live[p.id]
}

/** The axis label closest to [value], or null if the labels aren't numbers or there's nothing to match. */
private fun nearestLabelIndex(labels: List<String>, value: Double?): Int? {
    if (value == null) return null
    val numeric = labels.mapIndexedNotNull { i, s -> s.toDoubleOrNull()?.let { i to it } }
    return numeric.minByOrNull { (_, v) -> kotlin.math.abs(v - value) }?.first
}

@Composable
private fun TableDetail(state: UiState, vm: MainViewModel, name: String, editVersion: Int) {
    val result = remember(name, editVersion) { runCatching { vm.viewerTable(name) } }
    val table = result.getOrNull()
    if (table == null) {
        Text(result.exceptionOrNull()?.message ?: "Nothing open.", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp))
        return
    }
    var showInfo by rememberSaveable(name) { mutableStateOf(false) }
    val rowLive = table.y?.let { liveValueFor(state, it.name) }
    val colLive = table.x?.let { liveValueFor(state, it.name) }

    Column(Modifier.padding(top = 8.dp)) {
        Text(table.name, style = MaterialTheme.typography.titleMedium)
        Text(
            listOfNotNull(table.category, table.units.takeIf { it.isNotBlank() }).joinToString("  ·  "),
            style = MaterialTheme.typography.bodySmall,
        )
        if (table.values.size > 1) {
            Text("min ${table.text(table.min)}  ·  max ${table.text(table.max)}", style = MaterialTheme.typography.bodySmall)
        }
        table.description?.let { d ->
            val short = d.substringBefore("\nDetails:").substringBefore("Details:").trim()
            Text(
                if (showInfo) d else short,
                style = MaterialTheme.typography.bodySmall,
                maxLines = if (showInfo) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
            TextButton(onClick = { showInfo = !showInfo }) { Text(if (showInfo) "Less" else "More about this table") }
        }
        if (rowLive != null || colLive != null) {
            Text(
                "Live: " + listOfNotNull(
                    table.y?.takeIf { rowLive != null }?.let { "${it.name} ${TableView.format(rowLive!!, 1)}" },
                    table.x?.takeIf { colLive != null }?.let { "${it.name} ${TableView.format(colLive!!, 1)}" },
                ).joinToString("  ·  "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        HorizontalDivider()
        val switchOptions = remember(name) { vm.viewerSwitchOptions(name) }
        when {
            switchOptions != null -> SwitchEditor(vm, name, table, switchOptions)
            table.x != null && table.y != null -> Grid3D(table, nearestLabelIndex(table.y.labels, rowLive), nearestLabelIndex(table.x.labels, colLive))
            table.y != null -> List2D(table, nearestLabelIndex(table.y.labels, rowLive))
            else -> Single(table)
        }
    }
}

@Composable
private fun Single(t: TableView) {
    val valueText = t.values.firstOrNull()?.let { "${t.text(it)} ${t.units}".trim() } ?: "--"
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(valueText, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * A single on/off switch (a DTC enable bit, say): shows its current value and a menu of the other
 * values the definition knows. Picking one only edits the in-memory copy — see the "Save as new ROM"
 * banner to turn that into a file, and the Tune tab to ever write it to a (bench) ECU.
 */
@Composable
private fun SwitchEditor(vm: MainViewModel, name: String, t: TableView, options: List<String>) {
    var expanded by remember { mutableStateOf(false) }
    val currentText = t.values.firstOrNull()?.let { t.text(it) } ?: "--"
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
        Text(
            "Disabling a code only hides it from the ECU's own monitoring — it doesn't fix whatever the code was " +
                "warning about. Only disable ones you understand.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        Box(Modifier.padding(top = 12.dp)) {
            OutlinedButton(onClick = { expanded = true }) {
                Text("Currently: $currentText  ▾")
            }
            androidx.compose.material3.DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { opt ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(opt) },
                        onClick = { expanded = false; vm.viewerSetSwitch(name, opt) },
                    )
                }
            }
        }
    }
}

/** Blue (low) to red (high), so the shape of a map shows at a glance. */
private fun heat(t: TableView, v: Double): Color {
    if (!v.isFinite()) return Color(0xFF3C8D5A)
    val span = t.max - t.min
    val f = if (!span.isFinite() || span <= 0.0) 0.5f else ((v - t.min) / span).toFloat().coerceIn(0f, 1f)
    return if (f < 0.5f) lerp(Color(0xFF2E5C9E), Color(0xFF3C8D5A), f * 2) else lerp(Color(0xFF3C8D5A), Color(0xFFB8452F), (f - 0.5f) * 2)
}

@Composable
private fun List2D(t: TableView, liveRow: Int? = null) {
    val axis = t.y!!
    Text("${axisTitle(axis)}  →  ${t.units}", style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(vertical = 6.dp))
    LazyColumn {
        items(t.rows) { r ->
            val v = t.values[r]
            val span = (t.max - t.min).takeIf { it.isFinite() && it > 0.0 } ?: 1.0
            val barFraction = if (v.isFinite()) (0.05 + 0.95 * (v - t.min) / span).toFloat().coerceIn(0.02f, 1f) else 0.02f
            Row(
                Modifier.fillMaxWidth()
                    .then(if (r == liveRow) Modifier.border(2.dp, LIVE_HIGHLIGHT) else Modifier)
                    .padding(vertical = 3.dp, horizontal = if (r == liveRow) 2.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(axis.labels[r], style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(72.dp))
                Text(t.text(v), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(80.dp), textAlign = TextAlign.End)
                Box(
                    Modifier.padding(start = 10.dp).height(10.dp)
                        .fillMaxWidth(fraction = barFraction)
                        .background(heat(t, v)),
                )
            }
        }
    }
}

/** The table's current cell, when the ROM is being read live alongside it. */
private val LIVE_HIGHLIGHT = Color(0xFFFFEB3B)

@Composable
private fun Grid3D(t: TableView, liveRow: Int? = null, liveCol: Int? = null) {
    val x = t.x!!
    val y = t.y!!
    val cell = Modifier.width(58.dp).height(28.dp)
    Text(
        "Rows: ${axisTitle(y)}\nColumns: ${axisTitle(x)}",
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(vertical = 6.dp),
    )
    Box(Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
        Column {
            Row {
                Box(cell)
                x.labels.forEachIndexed { c, l -> GridText(l, cell, bold = true, live = c == liveCol) }
            }
            for (r in 0 until t.rows) {
                Row {
                    GridText(y.labels[r], cell, bold = true, live = r == liveRow)
                    for (c in 0 until t.cols) {
                        val v = t.value(r, c)
                        val isLive = r == liveRow && c == liveCol
                        Box(
                            cell.background(heat(t, v)).border(if (isLive) 2.dp else 0.5.dp, if (isLive) LIVE_HIGHLIGHT else Color(0x33000000)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(t.text(v), fontSize = 11.sp, color = Color.White, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** "Engine Speed (RPM)" stays as it is; a name without its units gets them added. */
private fun axisTitle(a: com.raytunes.definitions.AxisView): String =
    if (a.units.isBlank() || a.name.contains("(${a.units})")) a.name else "${a.name} (${a.units})"

@Composable
private fun GridText(text: String, modifier: Modifier, bold: Boolean, live: Boolean = false) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(
            text,
            fontSize = 11.sp,
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
            color = if (live) LIVE_HIGHLIGHT else Color.Unspecified,
            maxLines = 1,
        )
    }
}
