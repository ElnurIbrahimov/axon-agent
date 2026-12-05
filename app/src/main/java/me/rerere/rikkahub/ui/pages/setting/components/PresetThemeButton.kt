package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.PresetTheme
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.theme.deriveAppSurfaces

/**
 * A theme as a mini paper page: its own paper, a line of its ink, the owner's bubble and the
 * reply box with its accent dot, so each tile shows the theme's identity (paper, ink, accent),
 * not a pie of container colours. The chosen page carries a ring and a tick.
 */
@Composable
fun PresetThemeButton(
    theme: PresetTheme,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val darkMode = LocalDarkMode.current
    val scheme = theme.getColorScheme(darkMode)
    val surfaces = remember(theme, darkMode) { theme.surfaces?.invoke(darkMode) ?: deriveAppSurfaces(scheme, darkMode) }
    val app = MaterialTheme.colorScheme
    val pageShape = MaterialTheme.shapes.medium

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .clip(MaterialTheme.shapes.medium)
            .selectable(
                selected = selected,
                interactionSource = remember { MutableInteractionSource() },
                indication = LocalIndication.current,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.8f)
                .clip(pageShape)
                .background(scheme.background)
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) app.primary else MaterialTheme.appSurfaces.cardBorder,
                    shape = pageShape,
                ),
        ) {
            Canvas(modifier = Modifier.fillMaxSize().padding(8.dp)) {
                val w = size.width
                val h = size.height
                val line = 3.dp.toPx()
                // The owner's bubble, top right.
                drawRoundRect(
                    color = surfaces.userBubble,
                    topLeft = Offset(w * 0.4f, 0f),
                    size = Size(w * 0.6f, h * 0.17f),
                    cornerRadius = CornerRadius(h * 0.085f),
                )
                // The reply: three lines of the theme's ink.
                listOf(0.9f, 0.75f, 0.5f).forEachIndexed { index, length ->
                    drawRoundRect(
                        color = if (index == 2) scheme.onSurfaceVariant else scheme.onSurface,
                        topLeft = Offset(0f, h * 0.32f + index * line * 2.4f),
                        size = Size(w * length, line),
                        cornerRadius = CornerRadius(line / 2),
                    )
                }
                // The reply box with the accent's send dot.
                val boxTop = h * 0.76f
                val boxHeight = h - boxTop
                drawRoundRect(
                    color = surfaces.raised,
                    topLeft = Offset(0f, boxTop),
                    size = Size(w, boxHeight),
                    cornerRadius = CornerRadius(boxHeight / 2),
                )
                drawCircle(
                    color = scheme.primary,
                    radius = boxHeight * 0.32f,
                    center = Offset(w - boxHeight / 2, boxTop + boxHeight / 2),
                )
            }
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(app.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(HugeIcons.Tick01, contentDescription = null, tint = app.onPrimary, modifier = Modifier.size(12.dp))
                }
            }
        }
        ProvideTextStyle(
            value = MaterialTheme.typography.labelMedium.copy(
                color = if (selected) app.onSurface else app.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        ) {
            theme.name()
        }
    }
}

private const val THEME_GRID_COLUMNS = 4

@Composable
fun PresetThemeButtonGroup(
    themeId: String,
    modifier: Modifier = Modifier,
    onChangeTheme: (String) -> Unit,
) {
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .selectableGroup()
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        maxItemsInEachRow = THEME_GRID_COLUMNS,
    ) {
        PresetThemes.fastForEach { theme ->
            key(theme.id) {
                PresetThemeButton(
                    theme = theme,
                    selected = theme.id == themeId,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onChangeTheme(theme.id)
                    },
                )
            }
        }
        // 补齐最后一行的空位, 让每列宽度保持一致
        repeat((THEME_GRID_COLUMNS - PresetThemes.size % THEME_GRID_COLUMNS) % THEME_GRID_COLUMNS) {
            Spacer(modifier = Modifier.weight(1f))
        }
    }
}

@Preview(showBackground = true)
@Composable
fun PresetThemeButtonPreview() {
    var themeId by remember { mutableStateOf("ocean") }
    PresetThemeButtonGroup(
        themeId = themeId,
        onChangeTheme = { themeId = it }
    )
}
