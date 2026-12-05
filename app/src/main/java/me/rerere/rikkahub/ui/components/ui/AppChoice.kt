package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MultiChoiceSegmentedButtonRowScope
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonColors
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SelectableChipColors
import androidx.compose.material3.SingleChoiceSegmentedButtonRowScope
import androidx.compose.material3.TabRowDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * The kit's choice parts: a filter chip, segmented buttons and tab rows in the Clay look.
 * They take the stock parts' arguments, so a page switches by name only.
 */

/** A pill: raised when off, the soft accent with a tick when on, no outline. */
@Composable
fun AppFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    shape: Shape = CircleShape,
    colors: SelectableChipColors? = null,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        modifier = modifier,
        enabled = enabled,
        leadingIcon = leadingIcon ?: if (selected) {
            { Icon(HugeIcons.Tick02, contentDescription = null, modifier = Modifier.size(16.dp)) }
        } else {
            null
        },
        trailingIcon = trailingIcon,
        shape = shape,
        colors = colors ?: appFilterChipColors(),
        border = null,
    )
}

@Composable
fun appFilterChipColors(): SelectableChipColors {
    val surfaces = MaterialTheme.appSurfaces
    val colors = MaterialTheme.colorScheme
    return FilterChipDefaults.filterChipColors(
        containerColor = surfaces.raised,
        labelColor = colors.onSurfaceVariant,
        iconColor = colors.onSurfaceVariant,
        selectedContainerColor = surfaces.accentContainer,
        selectedLabelColor = surfaces.onAccentContainer,
        selectedLeadingIconColor = surfaces.onAccentContainer,
        selectedTrailingIconColor = surfaces.onAccentContainer,
    )
}

/** Segments on the raised colour; the chosen one in the soft accent, joined by hairlines. */
@Composable
fun appSegmentedColors(): SegmentedButtonColors {
    val surfaces = MaterialTheme.appSurfaces
    val colors = MaterialTheme.colorScheme
    return SegmentedButtonDefaults.colors(
        activeContainerColor = surfaces.accentContainer,
        activeContentColor = surfaces.onAccentContainer,
        activeBorderColor = surfaces.cardBorder,
        inactiveContainerColor = surfaces.raised,
        inactiveContentColor = colors.onSurfaceVariant,
        inactiveBorderColor = surfaces.cardBorder,
    )
}

@Composable
fun SingleChoiceSegmentedButtonRowScope.AppSegmentedButton(
    selected: Boolean,
    onClick: () -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: @Composable () -> Unit = { SegmentedButtonDefaults.Icon(selected) },
    label: @Composable () -> Unit,
) {
    SegmentedButton(
        selected = selected,
        onClick = onClick,
        shape = shape,
        modifier = modifier,
        enabled = enabled,
        colors = appSegmentedColors(),
        icon = icon,
        label = label,
    )
}

@Composable
fun MultiChoiceSegmentedButtonRowScope.AppSegmentedButton(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: @Composable () -> Unit = { SegmentedButtonDefaults.Icon(checked) },
    label: @Composable () -> Unit,
) {
    SegmentedButton(
        checked = checked,
        onCheckedChange = onCheckedChange,
        shape = shape,
        modifier = modifier,
        enabled = enabled,
        colors = appSegmentedColors(),
        icon = icon,
        label = label,
    )
}

private val IndicatorShape = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)

/** A tab row on the page colour with a short rounded terracotta mark under the chosen tab. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppTabRow(
    selectedTabIndex: Int,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") containerColor: Color = Color.Transparent,
    tabs: @Composable () -> Unit,
) {
    SecondaryTabRow(
        selectedTabIndex = selectedTabIndex,
        modifier = modifier,
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        indicator = {
            TabRowDefaults.PrimaryIndicator(
                modifier = Modifier.tabIndicatorOffset(selectedTabIndex, matchContentSize = true),
                width = Dp.Unspecified,
                color = MaterialTheme.colorScheme.primary,
                shape = IndicatorShape,
            )
        },
        divider = { HorizontalDivider(color = MaterialTheme.appSurfaces.cardBorder) },
        tabs = tabs,
    )
}

/** The scrolling form of [AppTabRow]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScrollableTabRow(
    selectedTabIndex: Int,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") containerColor: Color = Color.Transparent,
    edgePadding: Dp = 16.dp,
    minTabWidth: Dp = 72.dp,
    tabs: @Composable () -> Unit,
) {
    SecondaryScrollableTabRow(
        selectedTabIndex = selectedTabIndex,
        modifier = modifier,
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        edgePadding = edgePadding,
        minTabWidth = minTabWidth,
        indicator = {
            TabRowDefaults.PrimaryIndicator(
                modifier = Modifier.tabIndicatorOffset(selectedTabIndex, matchContentSize = true),
                width = Dp.Unspecified,
                color = MaterialTheme.colorScheme.primary,
                shape = IndicatorShape,
            )
        },
        divider = { HorizontalDivider(color = MaterialTheme.appSurfaces.cardBorder) },
        tabs = tabs,
    )
}
