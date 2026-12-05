package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.hooks.recordTapOrigin
import me.rerere.rikkahub.ui.modifier.pressScale
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.ui.theme.appSurfaces

object AppCardDefaults {
    /** The standard card padding. */
    val Padding = PaddingValues(16.dp)

    /** The padding of a dense card in a list (a memory, an idea, a run): 14 across, 12 down. */
    val CompactPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
}

/**
 * A soft card floating on the paper: card colour, large corners and the soft shadow.
 *
 * A card spans the width it is given, so cards in a column end on one line whatever their text
 * (a card that hugged its text ended at a different place on every row). A pill ([CircleShape])
 * hugs its content; any other card can by putting `Modifier.wrapContentWidth()` in [modifier].
 * A clickable card is also where the page it opens grows from (see TapOrigin).
 */
@Composable
fun AppCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    color: Color = MaterialTheme.appSurfaces.card,
    shape: Shape = MaterialTheme.shapes.large,
    contentPadding: PaddingValues = AppCardDefaults.Padding,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val surfaces = MaterialTheme.appSurfaces
    // The app surfaces name their text colour; contentColorFor would read Clay's raised fill
    // (equal to surfaceVariant) as a cue for the secondary grey.
    val contentColor = when (color) {
        surfaces.accentContainer -> surfaces.onAccentContainer
        surfaces.card, surfaces.raised, surfaces.codeBlock, surfaces.userBubble -> colors.onSurface
        else -> colors.contentColorFor(color).takeOrElse { colors.onSurface }
    }
    val interaction = remember { MutableInteractionSource() }
    // Full width first, so a caller's own width (wrapContentWidth, weight) still decides.
    val width = if (shape == CircleShape) Modifier else Modifier.fillMaxWidth()
    Column(
        modifier = width
            .then(modifier)
            .then(if (onClick != null) Modifier.pressScale(interaction).recordTapOrigin(shape) else Modifier)
            .softShadow(shape)
            .clip(shape)
            .background(color)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = LocalIndication.current,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                }
            )
            .padding(contentPadding),
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            content()
        }
    }
}
