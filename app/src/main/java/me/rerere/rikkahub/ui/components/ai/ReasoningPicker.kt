package me.rerere.rikkahub.ui.components.ai

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.material3.LocalContentColor
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.ReasoningLevel
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Idea
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.ToggleSurface
import kotlin.math.roundToInt
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet

private val levels = ReasoningLevel.entries
private val levelCount = levels.size

@Composable
fun ReasoningButton(
    modifier: Modifier = Modifier,
    onlyIcon: Boolean = false,
    reasoningLevel: ReasoningLevel,
    onUpdateReasoningLevel: (ReasoningLevel) -> Unit,
) {
    var showPicker by remember { mutableStateOf(false) }

    if (showPicker) {
        ReasoningPicker(
            reasoningLevel = reasoningLevel,
            onDismissRequest = { showPicker = false },
            onUpdateReasoningLevel = onUpdateReasoningLevel
        )
    }

    ToggleSurface(
        checked = reasoningLevel.isEnabled,
        onClick = { showPicker = true },
        modifier = modifier,
        // The icon-only composer variant has no visible text; name the control and expose
        // the current level so TalkBack is not left with an anonymous toggle.
        contentDescription = if (onlyIcon) stringResource(R.string.setting_provider_page_reasoning) else null,
        stateDescription = reasoningLevel.label(),
    ) {
        Row(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center
            ) {
                ReasoningIcon(reasoningLevel)
            }
            if (!onlyIcon) Text(stringResource(R.string.setting_provider_page_reasoning))
        }
    }
}

/**
 * [onEachOwn]: in a room, a button that hands each agent back its own level. [scopeNote]: a line
 * under the title saying what the level applies to.
 */
@Composable
fun ReasoningPicker(
    reasoningLevel: ReasoningLevel,
    onDismissRequest: () -> Unit = {},
    onUpdateReasoningLevel: (ReasoningLevel) -> Unit,
    onEachOwn: (() -> Unit)? = null,
    scopeNote: String? = null,
) {
    val currentIndex = levels.indexOf(reasoningLevel).coerceAtLeast(0)
    var sliderValue by remember { mutableFloatStateOf(currentIndex.toFloat()) }

    LaunchedEffect(currentIndex) {
        sliderValue = currentIndex.toFloat()
    }

    AppBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 标题
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.reasoning_picker_title),
                    style = MaterialTheme.typography.titleLarge,
                )
                if (scopeNote != null) {
                    Text(
                        text = scopeNote,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                }
                Text(
                    text = stringResource(R.string.reasoning_picker_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }

            // The level under the finger, while dragging; a light tick at each step.
            val shownLevel = levelAtSlider(levels, sliderValue)
            val haptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
            var lastShown by remember { mutableStateOf(shownLevel) }
            LaunchedEffect(shownLevel) {
                if (shownLevel != lastShown) {
                    haptics.tick()
                    lastShown = shownLevel
                }
            }
            // 当前等级展示
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val iconColor by animateColorAsState(
                    if (shownLevel.isEnabled) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface
                )
                Box(modifier = Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    ReasoningGlyph(shownLevel, color = iconColor, size = 32.dp)
                }
                Text(
                    text = shownLevel.label(),
                    style = MaterialTheme.typography.titleMedium,
                )
                // What the level costs: none, the model's call, or a thinking budget.
                Text(
                    text = shownLevel.costLine(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }

            // Material 3 1.5 draws a custom thumb and track only on the state-based slider.
            val sliderState = remember(levelCount) {
                // value, steps, range
                androidx.compose.material3.SliderState(sliderValue, levelCount - 2, 0f..(levelCount - 1).toFloat())
            }
            // A tap on a stop's name moves the slider too.
            LaunchedEffect(sliderState, sliderValue) {
                if (sliderState.value != sliderValue) sliderState.value = sliderValue
            }
            Slider(
                state = sliderState,
                onValueChange = {
                    sliderState.value = it
                    sliderValue = it
                },
                onValueChangeFinished = {
                    val snappedIndex = sliderValue.roundToInt().coerceIn(0, levelCount - 1)
                    sliderValue = snappedIndex.toFloat()
                    onUpdateReasoningLevel(levels[snappedIndex])
                },
                modifier = Modifier.fillMaxWidth(),
                thumb = {
                    Box(
                        modifier = Modifier
                            .size(ThumbSize)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.onPrimary)
                        )
                    }
                },
                track = { sliderState ->
                    SliderDefaults.Track(
                        sliderState = sliderState,
                        drawStopIndicator = null,
                        thumbTrackGapSize = 0.dp,
                    )
                }
            )
            // Each stop named under the slider; a tap on a name snaps to it.
            SliderStopLabels(
                labels = levels.map { it.label() },
                selected = levelAtSlider(levels, sliderValue).let(levels::indexOf),
                inset = ThumbSize / 2,
                onPick = { index ->
                    sliderValue = index.toFloat()
                    onUpdateReasoningLevel(levels[index])
                },
            )
            if (onEachOwn != null) {
                me.rerere.rikkahub.ui.components.ui.AppQuietButton(onClick = onEachOwn) {
                    Text(stringResource(R.string.composer_room_thinking_own))
                }
            }
        }
    }
}

private val ThumbSize = 28.dp

/** Names under a stepped slider, each centred on its stop and kept inside the row. */
@Composable
private fun SliderStopLabels(labels: List<String>, selected: Int, inset: Dp, onPick: (Int) -> Unit) {
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            labels.forEachIndexed { index, label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (index == selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { onPick(index) }
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                )
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val insetPx = inset.roundToPx()
        val span = (width - 2 * insetPx).coerceAtLeast(1)
        val step = if (measurables.size > 1) span / (measurables.size - 1) else span
        val placeables = measurables.map { it.measure(Constraints(maxWidth = step.coerceAtLeast(1))) }
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(width, height) {
            placeables.forEachIndexed { index, placeable ->
                val centre = insetPx + index * step
                val x = (centre - placeable.width / 2).coerceIn(0, (width - placeable.width).coerceAtLeast(0))
                placeable.placeRelative(x, 0)
            }
        }
    }
}

/**
 * The level the chat input shows. On a model on the phone the assistant's Auto means no thinking,
 * so it shows Off there; the stored level stays the assistant's, shared with its cloud models.
 */
internal fun shownReasoningLevel(stored: ReasoningLevel, onDevice: Boolean): ReasoningLevel =
    if (onDevice && stored == ReasoningLevel.AUTO) ReasoningLevel.OFF else stored

/** How many of the five bars a level fills: none for off and the model's default, all five at Max. */
internal fun thinkingBarsFilled(level: ReasoningLevel): Int = when (level) {
    ReasoningLevel.OFF, ReasoningLevel.AUTO -> 0
    ReasoningLevel.LOW -> 1
    ReasoningLevel.MEDIUM -> 2
    ReasoningLevel.HIGH -> 3
    ReasoningLevel.XHIGH -> 4
    ReasoningLevel.MAX -> 5
}

/** A level's glyph: a bulb for off and the model's default, rising bars that fill with the level. */
@Composable
internal fun ReasoningGlyph(level: ReasoningLevel, color: Color, size: Dp = 24.dp) {
    when (level) {
        ReasoningLevel.OFF -> Icon(HugeIcons.Idea, null, tint = color, modifier = Modifier.size(size))
        ReasoningLevel.AUTO -> Icon(HugeIcons.Idea01, null, tint = color, modifier = Modifier.size(size))
        else -> {
            val filled = thinkingBarsFilled(level)
            // Max fills in the accent colour.
            val fill = if (level == ReasoningLevel.MAX) MaterialTheme.colorScheme.primary else color
            val empty = color.copy(alpha = 0.25f)
            Canvas(modifier = Modifier.size(size * 0.8f)) {
                val count = 5
                val gap = this.size.width * 0.1f
                val barWidth = (this.size.width - gap * (count - 1)) / count
                for (i in 0 until count) {
                    val barHeight = this.size.height * (0.3f + 0.7f * (i + 1) / count)
                    drawRoundRect(
                        color = if (i < filled) fill else empty,
                        topLeft = Offset(i * (barWidth + gap), this.size.height - barHeight),
                        size = Size(barWidth, barHeight),
                        cornerRadius = CornerRadius(barWidth / 2f),
                    )
                }
            }
        }
    }
}

/** "1K", "16K", "1.5K": a thinking budget in short form. */
internal fun compactTokens(tokens: Int): String = when {
    tokens < 1_000 -> tokens.toString()
    tokens % 1_000 == 0 -> "${tokens / 1_000}K"
    else -> String.format(java.util.Locale.ROOT, "%.1fK", tokens / 1_000.0)
}

@Composable
private fun ReasoningLevel.costLine(): String = when (this) {
    ReasoningLevel.OFF -> stringResource(R.string.reasoning_line_off)
    ReasoningLevel.AUTO -> stringResource(R.string.reasoning_line_auto)
    else -> stringResource(R.string.reasoning_line_budget, compactTokens(budgetTokens))
}

@Composable
private fun ReasoningIcon(level: ReasoningLevel) {
    ReasoningGlyph(level, color = LocalContentColor.current)
}

@Composable
internal fun ReasoningLevel.label(): String = when (this) {
    ReasoningLevel.OFF -> stringResource(R.string.reasoning_off)
    ReasoningLevel.AUTO -> stringResource(R.string.reasoning_auto)
    ReasoningLevel.LOW -> stringResource(R.string.reasoning_light)
    ReasoningLevel.MEDIUM -> stringResource(R.string.reasoning_medium)
    ReasoningLevel.HIGH -> stringResource(R.string.reasoning_heavy)
    ReasoningLevel.XHIGH -> stringResource(R.string.reasoning_xhigh)
    ReasoningLevel.MAX -> stringResource(R.string.reasoning_max)
}

@Composable
@Preview(showBackground = true)
private fun ReasoningPickerPreview() {
    MaterialTheme {
        var level by remember { mutableStateOf(ReasoningLevel.AUTO) }
        ReasoningPicker(
            reasoningLevel = level,
            onUpdateReasoningLevel = { level = it }
        )
    }
}

/** The level at a (possibly mid-drag) slider position. */
internal fun levelAtSlider(levels: List<ReasoningLevel>, value: Float): ReasoningLevel =
    levels[kotlin.math.round(value).toInt().coerceIn(0, levels.lastIndex)]
