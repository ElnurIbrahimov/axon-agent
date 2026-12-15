package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.background
import me.rerere.rikkahub.ui.modifier.pressScale
import me.rerere.hugeicons.stroke.ArrowDown01
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.foundation.indication
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.GitFork
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.SourceSerif
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * The chat title in serif with "assistant · model" under it, then the codex quota and the
 * context meter as soft accent chips. Tapping the title opens this chat's options, tapping
 * "assistant · model" the model picker. As the header
 * narrows the chips yield (headerChipVisibility): the week quota first, then the meter.
 */
@Composable
internal fun ChatHeaderTitle(
    title: String,
    subtitle: String?,
    isEphemeral: Boolean,
    isFork: Boolean,
    codexFull: String?,
    codexShort: String?,
    meter: String?,
    meterLevel: ContextUsageLevel?,
    onOpenOptions: () -> Unit,
    onCodexClick: () -> Unit,
    onMeterClick: () -> Unit,
    /** A tap on "assistant · model" opens the model picker; null leaves it part of the title. */
    onSubtitleClick: (() -> Unit)? = null,
    /**
     * The model on its own: the line then reads "assistant · model ⌄" with two targets, the
     * assistant name for [onAssistantClick] and the model for [onSubtitleClick].
     */
    modelName: String? = null,
    onAssistantClick: (() -> Unit)? = null,
    /** The context used in percent; when known the meter is a small ring instead of a text chip. */
    meterPercent: Int? = null,
    /** What this chat has cost so far, as quiet text beside the ring; the text chip carries it in [meter]. */
    cost: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        // Not clipped: a clip would also cut the touch targets of the line below the title, which
        // reach past the column (headerTarget).
        modifier = Modifier
            .clickable(onClick = onOpenOptions)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (isEphemeral) {
                Icon(
                    imageVector = HugeIcons.ViewOff,
                    contentDescription = stringResource(R.string.incognito_label),
                    modifier = Modifier.size(12.dp),
                    tint = colors.primary,
                )
                Spacer(Modifier.width(4.dp))
            }
            if (isFork) {
                Icon(
                    imageVector = HugeIcons.GitFork,
                    contentDescription = stringResource(R.string.chat_forked_badge),
                    modifier = Modifier.size(12.dp),
                    tint = colors.onSurfaceVariant,
                )
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = SourceSerif),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (subtitle != null || codexFull != null || meter != null) {
            // The window's width, not the title slot's: the slot is about 200dp on a 384dp phone
            // between the drawer button and the actions, which always hid the context meter.
            val windowWidthDp = with(LocalDensity.current) {
                LocalWindowInfo.current.containerSize.width.toDp().value.toInt()
            }
            val chips = headerChipVisibility(widthDp = windowWidthDp, hasMeter = meter != null && meterPercent == null)
            // One fixed-height line: a chip's 48dp touch area used to push the whole header down
            // by about 6dp the moment the meter appeared after the first reply. Its targets are
            // taller all the same, reaching past the line (headerTarget).
            Row(
                modifier = Modifier.height(HEADER_LINE_HEIGHT),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (subtitle != null) {
                    if (modelName == null) {
                        HeaderSubtitleText(
                            text = subtitle,
                            onClick = onSubtitleClick,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    } else {
                        // The header has two icons now, so the assistant's name has room; the
                        // model still gets the rest of the line.
                        HeaderSubtitleText(
                            text = subtitle,
                            onClick = onAssistantClick,
                            modifier = Modifier.widthIn(max = 144.dp),
                        )
                        Text("·", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        HeaderModelLine(
                            modelName = modelName,
                            onClick = onSubtitleClick,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
                val codex = if (chips.showWeek) codexFull else codexShort ?: codexFull
                if (codex != null) HeaderChip(text = codex, level = null, onClick = onCodexClick)
                if (meterPercent != null) {
                    // The ring has no room for text, so the cost stands beside it, before the ring
                    // so it does not move when the ring appears.
                    if (cost != null) HeaderSubtitleText(text = cost, onClick = onMeterClick)
                    if (meterRingVisible(meterPercent, meterLevel)) {
                        ContextRing(percent = meterPercent, level = meterLevel, description = meter.orEmpty(), onClick = onMeterClick)
                    }
                } else if (chips.showMeter && meter != null) {
                    HeaderChip(text = meter, level = meterLevel, onClick = onMeterClick)
                }
            }
        }
    }
}

/** The height the header's second line takes in the layout. */
private val HEADER_LINE_HEIGHT = 32.dp

/**
 * How far a target on that line reaches past it, to the finger. The chat's top bar stays 64dp (a
 * compact header, like the Claude app's) and clips touches at its edge: under the line there are
 * only 4dp left in it (the title's padding and the bar's), so a target reaches 8dp up into the
 * title line and 4dp down, 44dp in all. 44dp, under the usual 48dp, is the owner's deliberate
 * exception for this header: he keeps the compact bar over full-size targets. The 8dp taken from
 * the title line is its lower third; the title's own tap (chat options) keeps the rest of it.
 */
private val HEADER_REACH_ABOVE = 8.dp
private val HEADER_REACH_BELOW = 4.dp

/** How tall each target on the line is to the finger. */
internal val HEADER_TOUCH_TARGET = HEADER_LINE_HEIGHT + HEADER_REACH_ABOVE + HEADER_REACH_BELOW

/**
 * A target on the header's second line: [touch] (its clickable) covers [HEADER_TOUCH_TARGET]
 * while the target takes only the line's 32dp in the layout, so the header does not grow. What
 * follows this modifier (the press indication, the content) sits on the line itself.
 */
internal fun Modifier.headerTarget(touch: Modifier): Modifier = this
    .layout { measurable, constraints ->
        val tall = HEADER_TOUCH_TARGET.roundToPx()
        val line = HEADER_LINE_HEIGHT.roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
        val placeable = measurable.measure(constraints.copy(minHeight = tall, maxHeight = tall))
        layout(placeable.width, line) {
            placeable.place(0, -HEADER_REACH_ABOVE.roundToPx())
        }
    }
    .then(touch)
    .padding(top = HEADER_REACH_ABOVE, bottom = HEADER_REACH_BELOW)

@Composable
private fun HeaderSubtitleText(text: String, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    if (onClick == null) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
        return
    }
    // The press shows on the 32dp line, the text centred in it; the finger has more (headerTarget).
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier.headerTarget(
            Modifier.clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .clip(MaterialTheme.shapes.small)
                .indication(interaction, LocalIndication.current)
                .heightIn(min = HEADER_LINE_HEIGHT)
                .wrapContentHeight(),
        )
    }
}

/** The model line's chevron, for tests. */
internal const val HEADER_MODEL_CHEVRON_TAG = "header_model_chevron"

/**
 * The model name with a small chevron: it looks like what it is, the model picker. With no
 * [onClick] (a sub-agent's read-only log) it is plain text, without the chevron.
 */
@Composable
private fun HeaderModelLine(modelName: String, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    // The finger has more than the line (headerTarget); the press shows on the 32dp line.
    Box(
        modifier = modifier.headerTarget(
            if (onClick != null) {
                Modifier.clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                )
            } else {
                Modifier
            },
        ),
        contentAlignment = Alignment.CenterStart,
    ) {
    Row(
        modifier = Modifier
            .pressScale(interaction)
            .clip(MaterialTheme.shapes.small)
            .then(if (onClick != null) Modifier.indication(interaction, LocalIndication.current) else Modifier)
            .heightIn(min = HEADER_LINE_HEIGHT),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = modelName,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (onClick != null) {
            Icon(
                imageVector = HugeIcons.ArrowDown01,
                contentDescription = null,
                modifier = Modifier.size(12.dp).testTag(HEADER_MODEL_CHEVRON_TAG),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    }
}

/** The cost stands beside the ring from a cent; below that it could only read "<$0.01". */
internal fun headerCostVisible(usd: Double?): Boolean = usd != null && usd >= 0.01

/** The ring shows from a quarter full, or sooner once the context is getting tight. */
internal fun meterRingVisible(percent: Int, level: ContextUsageLevel?): Boolean =
    percent >= 25 || (level != null && level != ContextUsageLevel.OK)

/** How full the context is, as a 20dp ring: quiet until it matters, warm then red as it fills. */
@Composable
internal fun ContextRing(percent: Int, level: ContextUsageLevel?, description: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val sweepColor = when (level) {
        ContextUsageLevel.DANGER -> colors.error
        ContextUsageLevel.WARN -> colors.tertiary
        else -> colors.primary
    }
    val track = colors.onSurfaceVariant.copy(alpha = 0.22f)
    val sweep by animateFloatAsState(
        targetValue = percent.coerceIn(0, 100) / 100f,
        animationSpec = tween(400, easing = FastOutSlowInEasing),
        label = "contextRing",
    )
    // 32dp wide in the line, taller to the finger (headerTarget); the press is a circle on the ring.
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .width(HEADER_LINE_HEIGHT)
            .headerTarget(
                Modifier
                    .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
                    .semantics { contentDescription = description },
            )
            .indication(interaction, ripple(bounded = false, radius = HEADER_LINE_HEIGHT / 2)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(20.dp)) {
            val stroke = 2.dp.toPx()
            val arcSize = Size(size.width - stroke, size.height - stroke)
            val topLeft = Offset(stroke / 2, stroke / 2)
            drawArc(track, 0f, 360f, useCenter = false, topLeft = topLeft, size = arcSize, style = Stroke(stroke))
            drawArc(
                sweepColor, -90f, 360f * sweep, useCenter = false, topLeft = topLeft, size = arcSize,
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
    }
}

/** A soft accent chip with a full-size touch target; a warning tints it, danger turns it red. */
@Composable
internal fun HeaderChip(text: String, level: ContextUsageLevel?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val surfaces = MaterialTheme.appSurfaces
    val (container, content) = when (level) {
        ContextUsageLevel.DANGER -> colors.errorContainer to colors.onErrorContainer
        ContextUsageLevel.WARN -> colors.tertiaryContainer to colors.onTertiaryContainer
        else -> surfaces.accentContainer to surfaces.onAccentContainer
    }
    // minimumInteractiveComponentSize cannot grow past the 32dp line; headerTarget reaches past it.
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .widthIn(min = 48.dp)
            .headerTarget(Modifier.clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick))
            .indication(interaction, LocalIndication.current),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .clip(CircleShape)
                .background(container)
                .padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
