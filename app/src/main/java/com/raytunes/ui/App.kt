package com.raytunes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.ConnectionState
import com.raytunes.MainViewModel
import com.raytunes.R
import com.raytunes.UiState
import java.util.Locale

private data class Tab(val label: String, val icon: ImageVector)

@Composable
private fun tabs() = listOf(
    Tab("Connect", ImageVector.vectorResource(R.drawable.ic_tab_connect)),
    Tab("Live", ImageVector.vectorResource(R.drawable.ic_tab_live)),
    Tab("Perf", ImageVector.vectorResource(R.drawable.ic_tab_timer)),
    Tab("Codes", ImageVector.vectorResource(R.drawable.ic_tab_codes)),
    Tab("Logs", ImageVector.vectorResource(R.drawable.ic_tab_logs)),
    Tab("Tuning", ImageVector.vectorResource(R.drawable.ic_tab_tune)),
)

@Composable
fun RayTunesApp(vm: MainViewModel) {
    val state by vm.state.collectAsState()
    var tab by rememberSaveable { mutableIntStateOf(0) }

    Scaffold(
        containerColor = RayColors.Bg,
        topBar = { CockpitTopBar(state) },
        bottomBar = {
            Column {
                HorizontalDivider(color = RayColors.BorderSubtle, thickness = 1.dp)
                NavigationBar(
                    containerColor = RayColors.Surface,
                    tonalElevation = 0.dp,
                ) {
                    tabs().forEachIndexed { i, t ->
                        NavigationBarItem(
                            selected = tab == i,
                            onClick = { tab = i },
                            icon = { Icon(t.icon, contentDescription = t.label, modifier = Modifier.size(22.dp)) },
                            label = {
                                Text(
                                    text = t.label,
                                    maxLines = 1,
                                    softWrap = false,
                                    fontSize = 11.sp,
                                    fontWeight = if (tab == i) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = RayColors.Blue,
                                selectedTextColor = RayColors.Blue,
                                indicatorColor = RayColors.BlueDim,
                                unselectedIconColor = RayColors.TextMuted,
                                unselectedTextColor = RayColors.TextMuted,
                            ),
                        )
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize().background(RayColors.Bg)) {
            when (tab) {
                0 -> ConnectScreen(state, vm)
                1 -> LiveScreen(state, vm, onGoToConnect = { tab = 0 })
                2 -> PerfScreen(state, vm)
                3 -> CodesScreen(state, vm, onGoToConnect = { tab = 0 })
                4 -> LogsScreen(state, vm, onGoToConnect = { tab = 0 }, onOpenDyno = { tab = 2 })
                else -> TuneScreen(state, vm)
            }
        }
    }
}

@Composable
private fun CockpitTopBar(state: UiState) {
    Surface(color = RayColors.Surface) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Brand mark
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = RayColors.TextPrimary, fontWeight = FontWeight.Black)) {
                            append("RAY")
                        }
                        withStyle(SpanStyle(color = RayColors.Blue, fontWeight = FontWeight.Black)) {
                            append("TUNED")
                        }
                    },
                    fontSize = 14.sp,
                    letterSpacing = 1.6.sp,
                    maxLines = 1,
                )

                // Hairline divider
                Box(
                    Modifier
                        .width(1.dp)
                        .height(16.dp)
                        .background(RayColors.Border),
                )

                // Connection status dot + short vehicle / state label
                val (dotColor, statusText) = when (state.connection) {
                    ConnectionState.Connected -> {
                        val shortCar = state.ecuInfo?.vehicle?.name
                            ?.replace("Subaru ", "", ignoreCase = true)
                            ?.takeIf { it.isNotBlank() }
                            ?: "Connected"
                        RayColors.Green to shortCar
                    }
                    ConnectionState.Connecting -> RayColors.Amber to "Connecting…"
                    ConnectionState.WaitingForCar -> RayColors.Amber to "Waiting for ignition"
                    ConnectionState.Disconnected -> RayColors.TextMuted to "Offline"
                }

                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = statusText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (state.connection == ConnectionState.Connected) RayColors.TextPrimary else RayColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Active REC pill when logging
                if (state.logging) {
                    StatusPill(
                        text = String.format(Locale.US, "REC · %,d", state.samplesLogged),
                        color = RayColors.Red,
                        bgColor = RayColors.RedDim,
                        dot = true,
                    )
                }

                // Live Hz telemetry pill when connected
                if (state.connection == ConnectionState.Connected) {
                    val fast = state.sampleRateHz >= 40.0
                    StatusPill(
                        text = String.format(Locale.US, "%.1f Hz", state.sampleRateHz),
                        color = if (fast) RayColors.Blue else RayColors.TextSecondary,
                        bgColor = if (fast) RayColors.BlueDim else RayColors.CardElevated,
                    )
                }
            }
            HorizontalDivider(color = RayColors.BorderSubtle, thickness = 1.dp)
        }
    }
}
