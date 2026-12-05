package me.rerere.rikkahub.ui.modifier

import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * The one depth effect, for floating things only (composer, cards, sheets, menus, the jump
 * pill): a wide soft shadow plus a tight contact shadow in the warm shadow colour. Shadows do
 * not read on a dark page, so dark mode draws a hairline edge instead.
 */
@Composable
fun Modifier.softShadow(shape: Shape = MaterialTheme.shapes.large): Modifier {
    val surfaces = MaterialTheme.appSurfaces
    return if (LocalDarkMode.current) {
        this.border(width = Dp.Hairline, color = surfaces.cardBorder, shape = shape)
    } else {
        this
            .dropShadow(shape, Shadow(radius = 16.dp, color = surfaces.cardShadow, offset = DpOffset(0.dp, 6.dp)))
            .dropShadow(shape, Shadow(radius = 3.dp, color = surfaces.cardShadow, offset = DpOffset(0.dp, 1.dp)))
    }
}
