package com.raytunes.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.raytunes.MainViewModel
import com.raytunes.UiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PerfScreen(state: UiState, vm: MainViewModel) {
    var mode by rememberSaveable { mutableIntStateOf(0) }
    val labels = listOf("Virtual Dyno", "Drag Timer")

    Column(Modifier.fillMaxSize()) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            labels.forEachIndexed { index, label ->
                SegmentedButton(
                    selected = mode == index,
                    onClick = { mode = index },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = labels.size),
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = RayColors.BlueDim,
                        activeContentColor = RayColors.Blue,
                        activeBorderColor = RayColors.Blue.copy(alpha = 0.5f),
                        inactiveContainerColor = RayColors.Surface,
                        inactiveContentColor = RayColors.TextSecondary,
                        inactiveBorderColor = RayColors.Border,
                    ),
                    label = { Text(label) },
                )
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (mode == 0) DynoScreen(state, vm) else TimerScreen(state, vm)
        }
    }
}
