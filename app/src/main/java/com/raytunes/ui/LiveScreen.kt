package com.raytunes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.ConnectionState
import com.raytunes.FlexFuelState
import com.raytunes.MainViewModel
import com.raytunes.UiState
import com.raytunes.params.DisplayUnit
import com.raytunes.params.Parameter
import com.raytunes.params.Quantity
import com.raytunes.protocol.FlexFuel

private enum class GaugeDensity(val label: String, val columns: Int) {
    TwoCol("2-Col", 2),
    ThreeCol("3-Col", 3),
    BigSix("Big 6", 2),
}

/** High-priority SH7254x SUBUDS channels scheduled first on the 100 Hz UDS 0x2A stream. */
private val FAST_PRIORITY_SUBUDS_IDS = setOf(
    "subuds_J01", "subuds_J08", "subuds_L04", "subuds_J04", "subuds_J15",
    "subuds_J05", "subuds_L09", "subuds_J19", "subuds_J35", "subuds_L05",
    "subuds_J10", "subuds_L11", "subuds_J21",
    "subuds_P8", "subuds_P25", "subuds_E10", "subuds_P10", "subuds_P74",
    "subuds_P12", "subuds_P78", "subuds_P66", "subuds_P58", "subuds_E12",
    "subuds_P36", "subuds_L13", "subuds_E6", "subuds_P3",
)

private data class GaugeTone(
    val valueColor: Color,
    val barColor: Color,
    val borderColor: Color,
)

/** Live knock / DAM / boost / coolant alert coloring (pure UI presentation). */
private fun gaugeTone(param: Parameter, value: Double?): GaugeTone {
    val defaultTone = GaugeTone(
        valueColor = RayColors.TextPrimary,
        barColor = RayColors.Blue,
        borderColor = RayColors.Border,
    )
    if (value == null || !value.isFinite()) return defaultTone
    val name = param.name.trim().lowercase()
    return when {
        // Feedback Knock Correction & Fine Learning Knock Correction
        param.id in setOf("subuds_L04", "subuds_L05", "subuds_E10", "subuds_E12", "subuds_D1114", "subuds_D130C") ||
            name.contains("feedback knock") || name.contains("fine learning knock") -> when {
            value <= -2.8 -> GaugeTone(RayColors.Red, RayColors.Red, RayColors.Red.copy(alpha = 0.7f))
            value <= -1.4 -> GaugeTone(RayColors.Amber, RayColors.Amber, RayColors.Amber.copy(alpha = 0.65f))
            value == 0.0 -> GaugeTone(RayColors.Green, RayColors.Green, RayColors.Border)
            else -> defaultTone
        }
        // Dynamic Advance Multiplier (DAM) / Ignition Advance Multiplier (IAM on BRZ/FR-S/86)
        param.id in setOf("subuds_J14", "subuds_P90", "subuds_D1113") ||
            name.contains("(dam)") || name.contains("ignition advance multiplier") || name == "iam" -> when {
            value < 0.75 -> GaugeTone(RayColors.Red, RayColors.Red, RayColors.Red.copy(alpha = 0.7f))
            value < 0.99 -> GaugeTone(RayColors.Amber, RayColors.Amber, RayColors.Amber.copy(alpha = 0.65f))
            else -> GaugeTone(RayColors.Green, RayColors.Green, RayColors.Border)
        }
        // Boost / Manifold Relative Pressure (gauge psi)
        param.id in setOf("subuds_J08", "subuds_P25", "boost") || name == "manifold relative pressure" -> when {
            value >= 22.0 -> GaugeTone(RayColors.Red, RayColors.Red, RayColors.Red.copy(alpha = 0.6f))
            value >= 15.0 -> GaugeTone(RayColors.Amber, RayColors.Amber, RayColors.Amber.copy(alpha = 0.55f))
            else -> defaultTone
        }
        // 2022+ VB WRX Manifold Absolute Pressure (psia, ~14.7 psia = 0 psig)
        param.id == "subuds_D76AF" || (name == "manifold pressure" && param.unit.equals("psia", ignoreCase = true)) -> when {
            value >= 36.7 -> GaugeTone(RayColors.Red, RayColors.Red, RayColors.Red.copy(alpha = 0.6f))
            value >= 29.7 -> GaugeTone(RayColors.Amber, RayColors.Amber, RayColors.Amber.copy(alpha = 0.55f))
            value >= 15.5 -> GaugeTone(RayColors.Blue, RayColors.Blue, RayColors.Border)
            else -> defaultTone
        }
        // Coolant Temperature (°F, as decoded: the chosen unit changes only the text shown)
        param.id in setOf("subuds_J02", "subuds_P2", "subuds_DF405", "coolant") || name.startsWith("coolant temp") -> when {
            value >= 225.0 -> GaugeTone(RayColors.Red, RayColors.Red, RayColors.Red.copy(alpha = 0.7f))
            value >= 215.0 -> GaugeTone(RayColors.Amber, RayColors.Amber, RayColors.Amber.copy(alpha = 0.65f))
            else -> defaultTone
        }
        else -> defaultTone
    }
}

/** Normalized 0..1 bar fill fraction using known tuning ranges or dynamic min..max. */
private fun gaugeFraction(param: Parameter, value: Double?, minVal: Double?, maxVal: Double?): Float {
    if (value == null || !value.isFinite()) return 0f
    val name = param.name.trim().lowercase()
    // Knock correction is 0° when clean and negative when pulling timing: invert so knock fills the bar.
    if (param.id in setOf("subuds_L04", "subuds_L05", "subuds_E10", "subuds_E12", "subuds_D1114", "subuds_D130C") ||
        name.contains("feedback knock") || name.contains("fine learning knock")
    ) {
        return (-value / 6.0).toFloat().coerceIn(0f, 1f)
    }
    val knownRange: Pair<Double, Double>? = when {
        param.id in setOf("subuds_J01", "subuds_P8", "subuds_D700C", "rpm") || name == "engine speed" -> 0.0 to 7000.0
        param.id in setOf("subuds_J08", "subuds_P25", "boost") || name == "manifold relative pressure" -> -12.0 to 25.0
        param.id == "subuds_D76AF" || (name == "manifold pressure" && param.unit.equals("psia", ignoreCase = true)) -> 3.0 to 40.0
        param.id in setOf("subuds_J15", "subuds_P74", "subuds_D7011", "throttle", "subuds_J33", "subuds_P30", "subuds_D10A6", "pedal", "subuds_J10", "subuds_P36", "subuds_L13", "subuds_D10AC") ||
            name in setOf("throttle position", "accelerator pedal", "wastegate duty", "wastegate duty (full resolution)") -> 0.0 to 100.0
        param.id in setOf("subuds_J14", "subuds_P90", "subuds_D1113") ||
            name.contains("(dam)") || name.contains("ignition advance multiplier") || name == "iam" -> 0.0 to 1.0
        param.id in setOf("subuds_J02", "subuds_P2", "subuds_DF405", "coolant") || name.startsWith("coolant temp") -> 60.0 to 235.0
        param.id in setOf("subuds_J03", "subuds_P11", "subuds_DF40F", "iat") || name.startsWith("intake air temp") -> 30.0 to 160.0
        param.id in setOf("subuds_J06", "subuds_P18", "subuds_D10A1") || name == "maf sensor voltage" -> 0.0 to 5.0
        param.id in setOf("subuds_J21", "subuds_J28", "subuds_P3", "subuds_P4", "subuds_DF406", "subuds_DF407", "stft", "ltft") ||
            name == "fuel correction" || name.startsWith("long-term fuel trim") -> -25.0 to 25.0
        param.id in setOf("subuds_J12", "subuds_P17", "subuds_D7042", "volts") || name == "battery voltage" -> 11.0 to 15.0
        param.id in setOf("subuds_J19", "subuds_J35", "subuds_P66", "subuds_P58", "subuds_D10BE", "lambda") ||
            param.unit.equals("lambda", ignoreCase = true) -> 0.7 to 1.2
        param.id == "afr" -> 10.0 to 17.0
        else -> null
    }
    val (lo, hi) = knownRange ?: run {
        val loDyn = minVal ?: return 0.5f
        val hiDyn = maxVal ?: return 0.5f
        if (hiDyn - loDyn < 1e-6) return 0.5f
        loDyn to hiDyn
    }
    return ((value - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f)
}

@Composable
fun LiveScreen(state: UiState, vm: MainViewModel, onGoToConnect: () -> Unit = {}) {
    if (state.connection != ConnectionState.Connected) {
        NotConnectedView(
            title = "Live Gauges Offline",
            message = "Connect to your Subaru to stream 100 Hz live telemetry.",
            onGoToConnect = onGoToConnect,
        )
        return
    }

    var editing by rememberSaveable { mutableStateOf(false) }
    var choosingUnits by rememberSaveable { mutableStateOf(false) }
    var densityIndex by rememberSaveable { mutableIntStateOf(0) }
    val density = GaugeDensity.entries[densityIndex % GaugeDensity.entries.size]

    Column(
        Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Compact single-row cockpit control bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!editing) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = RayColors.CardElevated,
                    border = BorderStroke(1.dp, RayColors.Border),
                    modifier = Modifier.clickable { densityIndex = (densityIndex + 1) % GaugeDensity.entries.size },
                ) {
                    Text(
                        text = density.label,
                        style = TabularStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = RayColors.Blue,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                TextButton(
                    onClick = { choosingUnits = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text("Units", fontSize = 13.sp, color = RayColors.TextSecondary)
                }
                TextButton(
                    onClick = { vm.resetMinMax() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text("Reset", fontSize = 13.sp, color = RayColors.TextSecondary)
                }
            } else {
                Text(
                    "Customize Gauges",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = RayColors.TextPrimary,
                )
            }

            Spacer(Modifier.weight(1f))

            TextButton(
                onClick = { editing = !editing },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    if (editing) "Done" else "Edit",
                    fontWeight = FontWeight.SemiBold,
                    color = if (editing) RayColors.Blue else RayColors.TextPrimary,
                )
            }

            if (!editing) LogButton(state, vm)
        }

        val match = state.ecuMatch
        if (!editing && match != null && !match.found && state.ecuInfo?.isSubaruEcu == true) {
            Text(
                text = match.whyStandard,
                style = MaterialTheme.typography.bodySmall,
                color = RayColors.Amber,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }

        if (!editing && state.flexFuel.supported) {
            FlexFuelLiveCard(state.flexFuel)
        }

        if (editing) EditLayout(state, vm) else Gauges(state, density, vm::showNextUnit)
    }

    if (choosingUnits) {
        UnitsDialog(
            defaults = state.defaultUnits,
            onDismiss = { choosingUnits = false },
            onPick = { quantity, unit -> vm.setDefaultUnit(quantity, unit) },
        )
    }
}

/** The saved units. A tap on a gauge changes one only until the app closes. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnitsDialog(
    defaults: Map<Quantity, DisplayUnit>,
    onDismiss: () -> Unit,
    onPick: (Quantity, DisplayUnit?) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Units") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Quantity.entries.forEach { quantity ->
                    Text(quantity.label, style = MaterialTheme.typography.labelMedium, color = RayColors.TextSecondary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = quantity !in defaults,
                            onClick = { onPick(quantity, null) },
                            label = { Text("Original") },
                        )
                        quantity.units.forEach { unit ->
                            FilterChip(
                                selected = defaults[quantity] == unit,
                                onClick = { onPick(quantity, unit) },
                                label = { Text(unit.label) },
                            )
                        }
                    }
                }
                Text(
                    "Tap a gauge to switch its unit for now. Logs always keep the original units.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextMuted,
                )
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun Gauges(state: UiState, density: GaugeDensity, onTapUnit: (Parameter) -> Unit) {
    val selectedParams = remember(state.available, state.selectedOrder) { state.selectedParams }
    val shown = if (density == GaugeDensity.BigSix) selectedParams.take(6) else selectedParams
    if (shown.isEmpty()) {
        CockpitCard(Modifier.fillMaxWidth()) {
            Text(
                "No gauges selected. Tap Edit to pick SUBUDS channels.",
                style = MaterialTheme.typography.bodyMedium,
                color = RayColors.TextSecondary,
                modifier = Modifier.padding(16.dp),
            )
        }
        return
    }

    val valueSize = when (density) {
        GaugeDensity.TwoCol -> 30.sp
        GaugeDensity.ThreeCol -> 22.sp
        GaugeDensity.BigSix -> 34.sp
    }
    val cardPad = when (density) {
        GaugeDensity.ThreeCol -> 9.dp
        GaugeDensity.BigSix -> 14.dp
        GaugeDensity.TwoCol -> 12.dp
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(density.columns),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 8.dp),
    ) {
        items(shown, key = { it.id }) { p ->
            val current = state.live[p.id]
            val minVal = state.liveMin[p.id]
            val maxVal = state.liveMax[p.id]
            val tone = gaugeTone(p, current)
            val fraction = gaugeFraction(p, current, minVal, maxVal)

            CockpitCard(
                modifier = Modifier.fillMaxWidth(),
                borderColor = tone.borderColor,
                containerColor = RayColors.Card,
                onClick = if (p.sourceUnit != null) ({ onTapUnit(p) }) else null,
            ) {
                Column(
                    Modifier.padding(cardPad),
                    verticalArrangement = Arrangement.spacedBy(if (density == GaugeDensity.BigSix) 8.dp else 5.dp),
                ) {
                    // Header row: parameter name + unit badge
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = p.name,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = if (density == GaugeDensity.ThreeCol) 10.sp else 11.sp,
                                lineHeight = if (density == GaugeDensity.ThreeCol) 13.sp else 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = RayColors.TextSecondary,
                            minLines = 2,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (p.unit.isNotBlank()) {
                            Text(
                                text = p.shownUnit(state.units),
                                style = TabularStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                                color = if (p.sourceUnit != null) RayColors.Blue else RayColors.TextMuted,
                                maxLines = 1,
                            )
                        }
                    }

                    // Big bold tabular hero readout
                    Text(
                        text = current?.let { p.shown(it, state.units) } ?: "--",
                        style = TabularStyle.copy(
                            fontSize = valueSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = tone.valueColor,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )

                    // Thin live horizontal range bar
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(RayColors.BorderSubtle),
                    ) {
                        if (fraction > 0f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fraction.coerceAtLeast(0.03f))
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(50))
                                    .background(tone.barColor),
                            )
                        }
                    }

                    // Compact tabular min / max footer
                    Row(Modifier.fillMaxWidth()) {
                        Text(
                            text = (if (density == GaugeDensity.ThreeCol) "L " else "min ") + (minVal?.let { p.shown(it, state.units) } ?: "--"),
                            style = TabularStyle.copy(fontSize = 10.sp),
                            color = RayColors.TextMuted,
                            maxLines = 1,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = (if (density == GaugeDensity.ThreeCol) "H " else "max ") + (maxVal?.let { p.shown(it, state.units) } ?: "--"),
                            style = TabularStyle.copy(fontSize = 10.sp),
                            color = RayColors.TextMuted,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** Reorder with the arrows, remove with X, search and add from the list below. Saved automatically. */
@Composable
private fun EditLayout(state: UiState, vm: MainViewModel) {
    val selectedIds = remember(state.selectedOrder) { state.selectedOrder.toSet() }
    val shown = remember(state.available, state.selectedOrder) { state.selectedParams }
    val hidden = remember(state.available, selectedIds) { state.available.filter { it.id !in selectedIds } }
    val locked = state.logging
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val q = searchQuery.trim()
    val filteredHidden = remember(hidden, q) {
        if (q.isEmpty()) {
            hidden
        } else {
            hidden.filter { p ->
                p.name.contains(q, ignoreCase = true) ||
                    p.unit.contains(q, ignoreCase = true) ||
                    p.id.contains(q, ignoreCase = true)
            }
        }
    }
    val hiddenGroups = remember(filteredHidden) { filteredHidden.groupBy { it.group } }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(bottom = 12.dp),
    ) {
        item {
            SectionHeader(
                title = "Shown (${shown.size})",
                subtitle = if (locked) {
                    "Stop logging to add or remove channels. You can still reorder."
                } else {
                    "Fewer channels = faster updates. Priority channels stream at up to 100 Hz."
                },
            )
        }
        itemsIndexed(shown, key = { _, p -> "shown-${p.id}" }) { index, p ->
            CockpitCard(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                p.name,
                                color = RayColors.TextPrimary,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (p.id in FAST_PRIORITY_SUBUDS_IDS) {
                                StatusPill("100 Hz", RayColors.Blue, RayColors.BlueDim)
                            }
                        }
                        Text(
                            p.shownUnit(state.units),
                            style = TabularStyle.copy(fontSize = 11.sp),
                            color = RayColors.TextMuted,
                        )
                    }
                    IconButton(onClick = { vm.moveParam(p.id, -1) }, enabled = index > 0) {
                        Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Move up")
                    }
                    IconButton(onClick = { vm.moveParam(p.id, +1) }, enabled = index < shown.size - 1) {
                        Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Move down")
                    }
                    IconButton(onClick = { vm.removeParam(p.id) }, enabled = !locked) {
                        Icon(Icons.Filled.Close, contentDescription = "Remove")
                    }
                }
            }
        }

        val showGroupHeaders = hiddenGroups.size > 1
        item {
            Spacer(Modifier.height(8.dp))
            SectionHeader(
                title = "Add values",
                subtitle = when {
                    hidden.isEmpty() -> "Everything this car supports is already shown."
                    !showGroupHeaders && hiddenGroups.size == 1 -> "${hiddenGroups.keys.single()} · ${filteredHidden.size} available"
                    else -> "${filteredHidden.size} available"
                },
            )
            if (hidden.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search SUBUDS channels (e.g. knock, boost, afr)…", fontSize = 13.sp) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = RayColors.TextMuted) },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = "Clear search")
                            }
                        }
                    } else {
                        null
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = RayColors.Blue,
                        unfocusedBorderColor = RayColors.Border,
                        focusedContainerColor = RayColors.Surface,
                        unfocusedContainerColor = RayColors.Surface,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (filteredHidden.isEmpty() && q.isNotEmpty()) {
            item {
                Text(
                    "No channels match \"$q\".",
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextMuted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        }

        hiddenGroups.forEach { (group, params) ->
            if (showGroupHeaders) {
                item(key = "group-$group") {
                    Text(
                        group,
                        style = MaterialTheme.typography.labelLarge,
                        color = RayColors.Blue,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
            params.forEach { p ->
                item(key = "hidden-${p.id}") {
                    CockpitCard(
                        modifier = Modifier.fillMaxWidth(),
                        borderColor = RayColors.BorderSubtle,
                        containerColor = RayColors.Surface,
                    ) {
                        Row(
                            Modifier.padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        p.name,
                                        color = RayColors.TextPrimary,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (p.id in FAST_PRIORITY_SUBUDS_IDS) {
                                        StatusPill("100 Hz", RayColors.Blue, RayColors.BlueDim)
                                    }
                                }
                                Text(
                                    p.shownUnit(state.units),
                                    style = TabularStyle.copy(fontSize = 11.sp),
                                    color = RayColors.TextMuted,
                                )
                            }
                            IconButton(onClick = { vm.addParam(p.id) }, enabled = !locked) {
                                Icon(Icons.Filled.Add, contentDescription = "Add", tint = RayColors.Blue)
                            }
                        }
                    }
                }
            }
        }

        item {
            TextButton(onClick = { vm.resetLayout() }, enabled = !locked, modifier = Modifier.padding(top = 8.dp)) {
                Text("Reset to default layout", color = RayColors.TextSecondary)
            }
        }
    }
}

@Composable
fun LogButton(state: UiState, vm: MainViewModel) {
    if (state.logging) {
        Button(
            onClick = { vm.stopLogging() },
            colors = ButtonDefaults.buttonColors(containerColor = RayColors.Red, contentColor = Color.White),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        ) { Text("Stop log", fontWeight = FontWeight.Bold) }
    } else {
        Button(
            onClick = { vm.startLogging() },
            enabled = state.connection == ConnectionState.Connected && state.selectedIds.isNotEmpty(),
            colors = ButtonDefaults.buttonColors(containerColor = RayColors.Blue, contentColor = Color(0xFF041322)),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        ) { Text("Start log", fontWeight = FontWeight.Bold) }
    }
}

/**
 * Compact Flex Fuel status card & warning banner on the Live tab.
 * Only rendered when the connected ROM passed [FlexFuel.detect] (read-only; never writes).
 */
@Composable
private fun FlexFuelLiveCard(ff: FlexFuelState) {
    val r = ff.reading ?: return
    var showDetails by rememberSaveable { mutableStateOf(false) }

    val warningText = when {
        !ff.engineRunning -> null
        r.status == FlexFuel.STATUS_OVER_LIMIT -> r.warningMessage()
        r.status == FlexFuel.STATUS_LOST && ff.lostWarningActive -> r.warningMessage()
        else -> null
    }
    val borderColor = when {
        warningText != null && r.status == FlexFuel.STATUS_OVER_LIMIT -> RayColors.Red.copy(alpha = 0.75f)
        warningText != null -> RayColors.Amber.copy(alpha = 0.75f)
        ff.engineRunning && r.status == FlexFuel.STATUS_GOOD -> RayColors.Green.copy(alpha = 0.45f)
        else -> RayColors.Border
    }

    CockpitCard(Modifier.fillMaxWidth(), borderColor = borderColor) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "FLEX FUEL",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp),
                    color = RayColors.TextSecondary,
                )
                StatusPill("Beta", RayColors.Amber, RayColors.AmberDim)
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = { showDetails = !showDetails },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text(if (showDetails) "Hide details" else "Details", fontSize = 11.sp, color = RayColors.TextMuted)
                }
            }

            if (!ff.engineRunning) {
                Text(
                    "Start the engine to see live ethanol content.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextMuted,
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Never show ethanol content as a live bright reading unless status is 1 or 3.
                        Text(
                            text = "E${r.ethanolPct}",
                            style = TabularStyle.copy(fontSize = 28.sp, fontWeight = FontWeight.Bold),
                            color = when {
                                r.status == FlexFuel.STATUS_OVER_LIMIT -> RayColors.Red
                                r.isLiveContent -> RayColors.Green
                                else -> RayColors.TextMuted
                            },
                        )
                        StatusPill(
                            text = r.statusLabel(),
                            color = when (r.status) {
                                FlexFuel.STATUS_GOOD -> RayColors.Green
                                FlexFuel.STATUS_OVER_LIMIT -> RayColors.Red
                                FlexFuel.STATUS_LOST -> RayColors.Amber
                                else -> RayColors.TextMuted
                            },
                            bgColor = when (r.status) {
                                FlexFuel.STATUS_GOOD -> RayColors.GreenDim
                                FlexFuel.STATUS_OVER_LIMIT -> RayColors.RedDim
                                FlexFuel.STATUS_LOST -> RayColors.AmberDim
                                else -> RayColors.CardElevated
                            },
                        )
                    }
                    val fuelSign = if (r.fuelCorrectionPct >= 0) "+" else ""
                    Text(
                        text = "Fuel $fuelSign${r.fuelCorrectionPct}% vs E10",
                        style = TabularStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = RayColors.TextSecondary,
                    )
                }

                Text(
                    text = "Map: ${r.mapLabel()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (r.mixPct > 0) RayColors.Blue else RayColors.TextSecondary,
                )
            }

            if (warningText != null) {
                val warnColor = if (r.status == FlexFuel.STATUS_OVER_LIMIT) RayColors.Red else RayColors.Amber
                val warnBg = if (r.status == FlexFuel.STATUS_OVER_LIMIT) RayColors.RedDim else RayColors.AmberDim
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = warnBg,
                    border = BorderStroke(1.dp, warnColor.copy(alpha = 0.6f)),
                ) {
                    Text(
                        text = warningText,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = warnColor,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            if (showDetails) {
                HorizontalDivider(color = RayColors.BorderSubtle)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (r.canSlot > 0) "Voltage: — (CAN box)"
                        else String.format(java.util.Locale.US, "Sensor voltage: %.2f V", r.volts),
                        style = TabularStyle.copy(fontSize = 11.sp),
                        color = RayColors.TextMuted,
                    )
                    Text(
                        text = when {
                            ff.isBrz && r.canSlot != 0 -> "CAN box: heard"
                            ff.isBrz -> "CAN box: not heard"
                            r.canSlot > 0 -> "CAN slot: ${r.canSlot}"
                            else -> "CAN slot: 0 (wire/none)"
                        },
                        style = TabularStyle.copy(fontSize = 11.sp),
                        color = RayColors.TextMuted,
                    )
                }
            }
        }
    }
}
