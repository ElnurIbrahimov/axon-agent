package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.appSurfaces

@Composable
fun ToggleSurface(
    checked: Boolean,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(50),
    onClick: () -> Unit = {},
    contentDescription: String? = null,
    stateDescription: String? = null,
    content: @Composable () -> Unit
) {
    val surfaces = MaterialTheme.appSurfaces
    val contentColor = if (checked) surfaces.onAccentContainer else MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = onClick,
        color = if (checked) surfaces.accentContainer else Color.Transparent,
        contentColor = contentColor,
        modifier = modifier.semantics {
            toggleableState = ToggleableState(checked)
            if (contentDescription != null) {
                this.contentDescription = contentDescription
                this.stateDescription = stateDescription ?: ""
            }
        },
        shape = shape,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        ProvideTextStyle(MaterialTheme.typography.labelLarge) {
            content()
        }
    }
}
