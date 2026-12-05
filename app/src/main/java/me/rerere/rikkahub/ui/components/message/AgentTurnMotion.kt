package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion

/**
 * The blocks of an assistant message as drawn: while [turnRunning] exactly [blocks]; once the turn
 * ends, the settled layout in the order the reader last saw, with the text that folded into the steps
 * still in its slot as not shown (wrap each text block in [FoldAway]). See [drawnBlocks].
 */
@Composable
fun rememberDrawnBlocks(blocks: List<MessagePartBlock>, turnRunning: Boolean): List<DrawnBlock> {
    val lastRunning = remember { RunningLayout() }
    if (turnRunning) lastRunning.blocks = blocks
    val running = if (turnRunning) null else lastRunning.blocks
    return remember(blocks, running) { drawnBlocks(running, blocks) }
}

/** The layout of the turn while it ran; read once, when it ends. */
private class RunningLayout {
    var blocks: List<MessagePartBlock>? = null
}

/**
 * Text that folds into the steps when its turn ends shrinks away in one beat instead of vanishing.
 * Text that is shown from the start is shown at once (no entrance).
 */
@Composable
fun FoldAway(
    shown: Boolean,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable () -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    AnimatedVisibility(
        visible = shown,
        enter = EnterTransition.None,
        exit = if (reducedMotion) {
            ExitTransition.None
        } else {
            shrinkVertically(tween(FOLD_MS, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) +
                fadeOut(tween(FOLD_MS / 2))
        },
        label = "foldAway",
    ) {
        // AnimatedVisibility stacks its children; a block may draw several, so keep the message
        // column's own alignment and spacing for them.
        Column(horizontalAlignment = horizontalAlignment, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            content()
        }
    }
}

/**
 * One slot for a thinking block: the reasoning-only card (live preview) and the steps line. When the
 * first tool call arrives the card fades into the line while the slot shrinks to it, in one beat,
 * instead of one being swapped for the other. [content] draws the card when its second argument is
 * true; the card fading out keeps the steps it last had (it never shows the new tool row).
 */
@Composable
fun ThinkingBlockMorph(
    steps: List<ThinkingStep>,
    modifier: Modifier = Modifier,
    content: @Composable (steps: List<ThinkingStep>, reasoningOnly: Boolean) -> Unit,
) {
    val reasoningOnly = steps.isNotEmpty() && steps.all { it is ThinkingStep.ReasoningStep }
    val lastCard = remember { CardSteps(steps) }
    if (reasoningOnly) lastCard.steps = steps
    val reducedMotion = rememberReducedMotion()
    AnimatedContent(
        targetState = reasoningOnly,
        modifier = modifier,
        transitionSpec = {
            if (reducedMotion) {
                (EnterTransition.None togetherWith ExitTransition.None).using(null)
            } else {
                (fadeIn(tween(MORPH_MS - 80, delayMillis = 80)) togetherWith fadeOut(tween(120)))
                    .using(SizeTransform(clip = true) { _, _ -> tween(MORPH_MS, easing = FastOutSlowInEasing) })
            }
        },
        contentAlignment = Alignment.TopStart,
        label = "thinkingBlockMorph",
    ) { card ->
        content(if (card) lastCard.steps else steps, card)
    }
}

/** The steps the reasoning-only card last drew. */
private class CardSteps(var steps: List<ThinkingStep>)

private const val FOLD_MS = 260
private const val MORPH_MS = 300
