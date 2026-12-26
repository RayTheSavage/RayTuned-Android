package com.raytunes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raytunes.R

/**
 * OLED Motorsport Cockpit palette (Accessport / Dragy / Subaru WR Blue inspired).
 */
object RayColors {
    val Bg = Color(0xFF090B0E)
    val Surface = Color(0xFF11151C)
    val Card = Color(0xFF151A23)
    val CardElevated = Color(0xFF1C222E)
    val Border = Color(0xFF252D3B)
    val BorderSubtle = Color(0xFF1C2330)

    val Blue = Color(0xFF3B9EFF)
    val BlueDim = Color(0x263B9EFF)
    val Amber = Color(0xFFFFB020)
    val AmberDim = Color(0x26FFB020)
    val Red = Color(0xFFFF4757)
    val RedDim = Color(0x26FF4757)
    val Green = Color(0xFF2ED573)
    val GreenDim = Color(0x262ED573)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)
}

/** Monospace tabular numerals so live telemetry values never jitter sideways. */
val TabularStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum",
)

private val RayColorScheme = darkColorScheme(
    primary = RayColors.Blue,
    onPrimary = Color(0xFF041322),
    secondary = RayColors.Amber,
    onSecondary = Color(0xFF1F1400),
    error = RayColors.Red,
    onError = Color(0xFFFFFFFF),
    background = RayColors.Bg,
    onBackground = RayColors.TextPrimary,
    surface = RayColors.Surface,
    onSurface = RayColors.TextPrimary,
    surfaceVariant = RayColors.Card,
    onSurfaceVariant = RayColors.TextSecondary,
    surfaceContainerLowest = RayColors.Bg,
    surfaceContainerLow = RayColors.Surface,
    surfaceContainer = RayColors.Card,
    surfaceContainerHigh = RayColors.CardElevated,
    surfaceContainerHighest = RayColors.CardElevated,
    outline = RayColors.Border,
    outlineVariant = RayColors.BorderSubtle,
)

@Composable
fun RayTunesTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = RayColorScheme, content = content)
}

/** Crisp OLED bordered card primitive used across all cockpit panels and gauge tiles. */
@Composable
fun CockpitCard(
    modifier: Modifier = Modifier,
    borderColor: Color = RayColors.Border,
    containerColor: Color = RayColors.Card,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val cardModifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier
    Card(
        modifier = cardModifier,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, borderColor),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        content = content,
    )
}

/** Motorsport status pill badge with optional glowing indicator dot. */
@Composable
fun StatusPill(
    text: String,
    color: Color,
    bgColor: Color,
    modifier: Modifier = Modifier,
    dot: Boolean = false,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = bgColor,
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (dot) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(color),
                )
            }
            Text(
                text = text,
                style = TabularStyle.copy(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp,
                ),
                color = color,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** Uppercase tracked motorsport section header with optional subtitle and trailing action. */
@Composable
fun SectionHeader(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title.uppercase(),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                ),
                color = RayColors.TextSecondary,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextMuted,
                )
            }
        }
        trailing?.invoke()
    }
}

/** Centered cockpit empty state shown when a screen requires an active ECU connection. */
@Composable
fun NotConnectedView(
    title: String,
    message: String,
    onGoToConnect: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        CockpitCard(
            modifier = Modifier.fillMaxWidth(),
            borderColor = RayColors.Border,
            containerColor = RayColors.Card,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(RayColors.BlueDim),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = ImageVector.vectorResource(R.drawable.ic_tab_connect),
                        contentDescription = null,
                        tint = RayColors.Blue,
                        modifier = Modifier.size(26.dp),
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = RayColors.TextPrimary,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = RayColors.TextSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Button(onClick = onGoToConnect) {
                    Text("Go to Connect", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
