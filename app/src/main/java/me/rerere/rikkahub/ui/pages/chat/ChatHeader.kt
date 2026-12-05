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
import androidx.compose.material3.minimumInteractiveComponentSize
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
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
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
            // by about 6dp the moment the meter appeared after the first reply.
            Row(
                modifier = Modifier.height(32.dp),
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

@Composable
private fun HeaderSubtitleText(text: String, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.then(
            if (onClick != null) {
                // A 32dp tall target around the 16dp line, the text centred in it.
                Modifier
                    .clip(MaterialTheme.shapes.small)
                    .clickable(role = Role.Button, onClick = onClick)
                    .heightIn(min = 32.dp)
                    .wrapContentHeight()
            } else {
                Modifier
            }
        ),
    )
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
    Row(
        modifier = modifier
            .pressScale(interaction)
            .clip(MaterialTheme.shapes.small)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = LocalIndication.current,
                        role = Role.Button,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                }
            )
            .heightIn(min = 32.dp),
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
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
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
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clickable(role = Role.Button, onClick = onClick),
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
