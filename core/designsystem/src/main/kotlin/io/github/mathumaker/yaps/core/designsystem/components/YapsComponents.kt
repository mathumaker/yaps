package io.github.mathumaker.yaps.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.clockEmojiBadge

/**
 * Compute-cost badge using clock emojis (🕒 / 🕒🕒 / 🕒🕒🕒) — never milliseconds.
 */
@Composable
fun ClockCostBadge(
    clocks: Int,
    modifier: Modifier = Modifier,
    studioDark: Boolean = true,
) {
    val bg = if (studioDark) YapsColors.StudioElevated else MaterialTheme.colorScheme.surfaceContainerLow
    val border = if (studioDark) YapsColors.StudioBorder else MaterialTheme.colorScheme.outlineVariant
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(4.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = clockEmojiBadge(clocks),
            fontSize = 10.sp,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
        )
    }
}

/**
 * Localized, non-blocking per-page processing badge shown on individual page thumbnails/canvases.
 * Never blocks the rest of the UI!
 */
@Composable
fun PerPageStatusChip(
    label: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(YapsColors.StudioElevated.copy(alpha = 0.92f))
            .border(1.dp, YapsColors.StudioBorder, CircleShape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(11.dp),
            strokeWidth = 1.6.dp,
            color = YapsColors.Primary,
            trackColor = YapsColors.StudioBorder,
        )
        Text(
            text = label,
            style = LocalYapsMono.current.monoSm,
            color = YapsColors.OnStudio,
        )
    }
}

@Composable
fun HairlineDivider(
    modifier: Modifier = Modifier,
    studioDark: Boolean = false,
    thickness: Dp = 1.dp,
) {
    Box(
        modifier = modifier
            .background(if (studioDark) YapsColors.StudioBorder else MaterialTheme.colorScheme.outlineVariant)
            .size(width = Dp.Unspecified, height = thickness),
    )
}
