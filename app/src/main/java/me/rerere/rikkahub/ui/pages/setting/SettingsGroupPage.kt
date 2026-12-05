package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppRowIcon
import me.rerere.rikkahub.ui.components.ui.groupTile
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.hooks.rememberColorMode
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.presets.ClayDarkScheme
import me.rerere.rikkahub.ui.theme.presets.ClayLightScheme
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesDark
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/** One settings group, drawn from SettingsTree, with the status values of its rows. */
@Composable
fun SettingsGroupPage(groupId: String, vm: SettingVM = koinViewModel()) {
    val navController = LocalNavController.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val group = remember(groupId) { SettingsTree.firstOrNull { it.id.name == groupId } ?: SettingsTree.first() }
    val statuses = rememberSettingsStatuses(group, settings)
    val alerts = rememberSettingsAlerts(settings)
    var colorMode by rememberColorMode()

    SettingsGroupContent(
        group = group,
        developerMode = settings.developerMode,
        statusFor = { row -> row.status?.let { statuses[it] } },
        alertFor = { row -> row.route?.let { alerts[it] } },
        onRow = { row ->
            when (row.action) {
                SettingsRowAction.Navigate -> row.route?.let { navController.navigate(it) }
                // Drawn as the picture tiles, never as a row.
                SettingsRowAction.ColorMode -> Unit
            }
        },
        colorMode = colorMode,
        onColorMode = { mode ->
            colorMode = mode
            // The theme reads the mode from preferences; reopening the page applies it at once.
            val here = Screen.SettingGroup(group.id.name)
            navController.navigate(here) { popUpTo(here) { inclusive = true } }
        },
    )
}

/** The colour modes in the order the tiles show them. */
internal val ColorModeTileOrder = listOf(ColorMode.LIGHT, ColorMode.DARK, ColorMode.SYSTEM)

/**
 * The colour mode as three picture tiles side by side (Light, Dark, System), each a small
 * preview of the page with its label under it; the [current] mode is outlined in the accent.
 */
@Composable
internal fun ColorModeCard(title: String, icon: ImageVector, current: ColorMode, onSelect: (ColorMode) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .groupTile(MaterialTheme.shapes.large)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            AppRowIcon(icon = icon)
            Text(text = title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ColorModeTileOrder.forEach { mode ->
                ColorModeTile(
                    mode = mode,
                    selected = mode == current,
                    onClick = { onSelect(mode) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ColorModeTile(mode: ColorMode, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    Column(
        modifier = modifier
            .clip(shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1.3f)
                .clip(shape)
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) colors.primary else colors.outlineVariant,
                    shape = shape,
                ),
        ) {
            when (mode) {
                ColorMode.LIGHT -> drawModePreview(dark = false)
                ColorMode.DARK -> drawModePreview(dark = true)
                ColorMode.SYSTEM -> {
                    drawModePreview(dark = false)
                    val darkHalf = Path().apply {
                        moveTo(size.width, 0f)
                        lineTo(size.width, size.height)
                        lineTo(0f, size.height)
                        close()
                    }
                    clipPath(darkHalf) { drawModePreview(dark = true) }
                }
            }
        }
        Text(
            text = colorModeLabel(mode),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) colors.onSurface else colors.onSurfaceVariant,
        )
    }
}

/** A mini page in the Clay light or dark tokens: a card with two grey lines and a terracotta dot. */
private fun DrawScope.drawModePreview(dark: Boolean) {
    val scheme = if (dark) ClayDarkScheme else ClayLightScheme
    val card = if (dark) ClaySurfacesDark.card else ClaySurfacesLight.card
    drawRect(scheme.background)
    val inset = size.minDimension * 0.12f
    val corner = CornerRadius(6.dp.toPx())
    drawRoundRect(card, topLeft = Offset(inset, inset), size = Size(size.width - 2 * inset, size.height - 2 * inset), cornerRadius = corner)
    val line = scheme.onSurfaceVariant.copy(alpha = 0.6f)
    val lineHeight = 3.dp.toPx()
    val lineRadius = CornerRadius(lineHeight / 2)
    val textStart = inset * 2
    drawRoundRect(line, topLeft = Offset(textStart, inset * 2), size = Size(size.width * 0.42f, lineHeight), cornerRadius = lineRadius)
    drawRoundRect(line, topLeft = Offset(textStart, inset * 2 + lineHeight * 2.4f), size = Size(size.width * 0.28f, lineHeight), cornerRadius = lineRadius)
    val dot = size.minDimension * 0.09f
    drawCircle(scheme.primary, radius = dot, center = Offset(size.width - inset * 2 - dot, size.height - inset * 2 - dot))
}

@Composable
internal fun SettingsGroupContent(
    group: SettingsGroup,
    developerMode: Boolean,
    statusFor: (SettingsRow) -> String?,
    onRow: (SettingsRow) -> Unit,
    /** A row whose page needs a look shows this line, in red, instead of its status. */
    alertFor: (SettingsRow) -> String? = { null },
    colorMode: ColorMode = ColorMode.SYSTEM,
    onColorMode: (ColorMode) -> Unit = {},
) {
    val (modeRows, rows) = group.rows
        .filter { developerMode || !it.developerOnly }
        .partition { it.action == SettingsRowAction.ColorMode }
    AppPage(title = stringResource(group.titleRes)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            modeRows.firstOrNull()?.let { modeRow ->
                item("color_mode") {
                    ColorModeCard(
                        title = stringResource(modeRow.titleRes),
                        icon = modeRow.icon,
                        current = colorMode,
                        onSelect = onColorMode,
                    )
                }
            }
            if (rows.isNotEmpty()) {
                item(group.id.name) {
                    AppCardGroup {
                        rows.forEach { entry ->
                            val alert = alertFor(entry)
                            row(
                                title = entry.titleRes,
                                subtitle = entry.descriptionRes,
                                icon = entry.icon,
                                tint = group.tint,
                                status = alert ?: statusFor(entry),
                                onClick = { onRow(entry) },
                                alert = alert != null,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun colorModeLabel(mode: ColorMode): String = when (mode) {
    ColorMode.SYSTEM -> stringResource(R.string.setting_page_color_mode_system)
    ColorMode.LIGHT -> stringResource(R.string.setting_page_color_mode_light)
    ColorMode.DARK -> stringResource(R.string.setting_page_color_mode_dark)
}
