package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.modifier.pressScale
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces

/** A rounded card-coloured panel with a soft edge - the one menu style. */
@Composable
fun AppDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val dark = LocalDarkMode.current
    val surfaces = MaterialTheme.appSurfaces
    // The menu popup draws its own surface, so the soft-shadow look is matched here: a
    // platform shadow in light mode, a hairline edge in dark mode.
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.padding(horizontal = 4.dp),
        offset = offset,
        shape = MaterialTheme.shapes.medium,
        containerColor = surfaces.card,
        tonalElevation = 0.dp,
        shadowElevation = if (dark) 0.dp else 8.dp,
        border = if (dark) BorderStroke(Dp.Hairline, surfaces.cardBorder) else null,
    ) {
        // DropdownMenu has no content-colour slot; its Surface would pick contentColorFor(card).
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) { content() }
    }
}

/** A menu row: 20dp icon, rounded highlight; [destructive] draws it in the error colour. */
@Composable
fun AppMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val itemInteraction = remember { MutableInteractionSource() }
    DropdownMenuItem(
        text = text,
        onClick = onClick,
        modifier = modifier
            .pressScale(itemInteraction)
            .clip(MaterialTheme.shapes.small),
        interactionSource = itemInteraction,
        leadingIcon = leadingIcon?.let { icon ->
            { Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { icon() } }
        },
        trailingIcon = trailingIcon,
        enabled = enabled,
        colors = MenuDefaults.itemColors(
            textColor = if (destructive) colors.error else colors.onSurface,
            leadingIconColor = if (destructive) colors.error else colors.onSurfaceVariant,
        ),
        contentPadding = PaddingValues(horizontal = 12.dp),
    )
}
