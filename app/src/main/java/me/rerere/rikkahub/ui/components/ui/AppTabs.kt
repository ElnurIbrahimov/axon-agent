package me.rerere.rikkahub.ui.components.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import me.rerere.rikkahub.ui.theme.AppMotion
import me.rerere.rikkahub.ui.theme.AppSurfaces
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * The selected tab's pill. In light it is the card riding on the raised track; in dark the card
 * is darker than the raised track, which made the selected tab look pressed in, so dark takes
 * the scheme's highest container, a step lighter than the track.
 */
internal fun tabPillColor(surfaces: AppSurfaces, scheme: ColorScheme, dark: Boolean): Color =
    if (dark) scheme.surfaceContainerHighest else surfaces.card

/** A segmented control: a raised pill track, the selected tab a soft card riding on it. */
@Composable
fun AppTabs(
    tabs: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val surfaces = MaterialTheme.appSurfaces
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    val motion = AppMotion.current
    val pill = tabPillColor(surfaces, colors, dark)
    // The track clips, so softShadow's wide blur would be cut along its edge. The selected pill
    // keeps only a contact shadow that fits in its 4dp inset; dark mode keeps the hairline.
    val lift = if (dark) {
        Modifier.border(Dp.Hairline, surfaces.cardBorder, CircleShape)
    } else {
        Modifier.dropShadow(CircleShape, Shadow(radius = 3.dp, color = surfaces.cardShadow, offset = DpOffset(0.dp, 1.dp)))
    }
    val haptics = rememberAppHaptics()
    // Where each tab sits (x, width, height in px): the one pill slides between them.
    val slots = remember(tabs.size) { mutableStateListOf<Triple<Float, Float, Float>>().apply { repeat(tabs.size) { add(Triple(0f, 0f, 0f)) } } }
    val target = slots.getOrNull(selectedIndex)
    val pillX by animateFloatAsState(target?.first ?: 0f, motion.spatial(), label = "tabPillX")
    val pillWidth by animateFloatAsState(target?.second ?: 0f, motion.spatial(), label = "tabPillWidth")
    val density = LocalDensity.current
    val labelStyle = MaterialTheme.typography.labelLarge
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(surfaces.raised)
            .padding(horizontal = 4.dp),
    ) {
        if (pillWidth > 0f && target != null) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(pillX.roundToInt(), 0) }
                    .size(with(density) { pillWidth.toDp() }, with(density) { target.third.toDp() })
                    .padding(vertical = 4.dp)
                    .then(lift)
                    .clip(CircleShape)
                    .background(pill),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                val interaction = remember { MutableInteractionSource() }
                val textColor by animateColorAsState(
                    if (selected) colors.onSurface else colors.onSurfaceVariant,
                    motion.fastEffects(),
                    label = "tabText",
                )
                // The touch target is the track's full 48dp height; the pill is drawn 4dp inside it
                // and carries the ripple.
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .onPlaced { coords ->
                            slots[index] = Triple(
                                coords.positionInParent().x,
                                coords.size.width.toFloat(),
                                coords.size.height.toFloat(),
                            )
                        }
                        .selectable(
                            selected = selected,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Tab,
                            onClick = {
                                if (!selected) haptics.tick()
                                onSelect(index)
                            },
                        )
                        .heightIn(min = 48.dp)
                        .padding(vertical = 4.dp)
                        .clip(CircleShape)
                        .indication(interaction, LocalIndication.current)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    // A long label ("Realized 12") steps down a size before it would cut off.
                    BasicText(
                        text = label,
                        style = labelStyle,
                        // Read as it draws: the colour fade never re-lays the label out.
                        color = { textColor },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        autoSize = TextAutoSize.StepBased(
                            minFontSize = 11.sp,
                            maxFontSize = labelStyle.fontSize,
                            stepSize = 0.5.sp,
                        ),
                    )
                }
            }
        }
    }
}
