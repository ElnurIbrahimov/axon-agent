package me.rerere.rikkahub.ui.components.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.graphics.lerp
import me.rerere.rikkahub.ui.theme.AppMotion
import me.rerere.rikkahub.ui.theme.appSurfaces
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class SwitchSize {
    Small,
    Medium,
    Large
}

/**
 * The off switch's ink, for the track's edge and the thumb's ring: most of the way from the
 * outline to the secondary text colour. Clay's outline alone was 1.9:1 against the track and
 * 2.35:1 against a card; this reaches the 3:1 a control's boundary needs on paper, card, raised
 * and its own track, light and dark (SemanticSurfacesTest).
 */
internal fun switchOffInk(scheme: ColorScheme): Color = lerp(scheme.outline, scheme.onSurfaceVariant, 0.7f)

@Composable
fun Switch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
    size: SwitchSize = SwitchSize.Medium,
    enabled: Boolean = true,
    trackColor: Color = MaterialTheme.colorScheme.primary,
    trackColorUnchecked: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    thumbColor: Color = MaterialTheme.colorScheme.onPrimary,
    thumbColorUnchecked: Color = MaterialTheme.appSurfaces.card,
) {
    val dimensions = when (size) {
        SwitchSize.Small -> SwitchDimensions(trackWidth = 32.dp, trackHeight = 18.dp, thumbSize = 14.dp, thumbPadding = 2.dp)
        SwitchSize.Medium -> SwitchDimensions(trackWidth = 38.dp, trackHeight = 22.dp, thumbSize = 18.dp, thumbPadding = 2.dp)
        SwitchSize.Large -> SwitchDimensions(trackWidth = 46.dp, trackHeight = 26.dp, thumbSize = 22.dp, thumbPadding = 2.dp)
    }
    val haptic = LocalHapticFeedback.current
    val motion = AppMotion.current
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) dimensions.trackWidth - dimensions.thumbSize - dimensions.thumbPadding * 2 else 0.dp,
        animationSpec = motion.fastSpatial(),
        label = "thumbOffset",
    )
    val alpha = if (enabled) 1f else 0.38f
    val track by animateColorAsState(
        targetValue = (if (checked) trackColor else trackColorUnchecked).copy(alpha = alpha),
        animationSpec = motion.fastEffects(),
        label = "track",
    )
    val thumb = (if (checked) thumbColor else thumbColorUnchecked).copy(alpha = alpha)
    // Off, the track and the card-coloured thumb each get a 1dp edge in the off ink, so the
    // control and its state read at 3:1 on any surface.
    val offInk = switchOffInk(MaterialTheme.colorScheme).copy(alpha = alpha)
    val edge by animateColorAsState(
        targetValue = if (checked) Color.Transparent else offInk,
        animationSpec = motion.fastEffects(),
        label = "edge",
    )

    // The track is slim; the touch target stays a full 48dp around it.
    Box(
        modifier = modifier
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onValueChange = {
                    haptic.performHapticFeedback(if (it) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
                    onCheckedChange?.invoke(it)
                },
            )
            .minimumInteractiveComponentSize(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = dimensions.trackWidth, height = dimensions.trackHeight)
                .clip(RoundedCornerShape(50))
                .background(track)
                .border(1.dp, edge, RoundedCornerShape(50)),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .padding(dimensions.thumbPadding)
                    .offset(x = thumbOffset)
                    .size(dimensions.thumbSize)
                    .clip(CircleShape)
                    .background(thumb)
                    .border(1.dp, edge, CircleShape)
            )
        }
    }
}

private data class SwitchDimensions(
    val trackWidth: Dp,
    val trackHeight: Dp,
    val thumbSize: Dp,
    val thumbPadding: Dp
)

@Composable
@Preview(showBackground = true)
private fun SwitchPreview() {
    Column(
        modifier = Modifier.padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        var checkedSmall by remember { mutableStateOf(true) }
        var checkedMedium by remember { mutableStateOf(true) }
        var checkedLarge by remember { mutableStateOf(true) }
        var unchecked by remember { mutableStateOf(false) }

        Text("Small", style = MaterialTheme.typography.labelMedium)
        Switch(
            checked = checkedSmall,
            onCheckedChange = { checkedSmall = it },
            size = SwitchSize.Small
        )

        Text("Medium (Default)", style = MaterialTheme.typography.labelMedium)
        Switch(
            checked = checkedMedium,
            onCheckedChange = { checkedMedium = it },
            size = SwitchSize.Medium
        )

        Text("Large", style = MaterialTheme.typography.labelMedium)
        Switch(
            checked = checkedLarge,
            onCheckedChange = { checkedLarge = it },
            size = SwitchSize.Large
        )

        Text("Unchecked", style = MaterialTheme.typography.labelMedium)
        Switch(
            checked = unchecked,
            onCheckedChange = { unchecked = it },
            size = SwitchSize.Medium
        )

        Text("Disabled", style = MaterialTheme.typography.labelMedium)
        Switch(
            checked = true,
            onCheckedChange = {},
            size = SwitchSize.Medium,
            enabled = false
        )
    }
}
