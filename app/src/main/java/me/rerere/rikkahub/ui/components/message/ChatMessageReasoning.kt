package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.movableContentOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.ui.components.richtext.GlideViewport
import me.rerere.rikkahub.ui.components.richtext.LocalReplyStreaming
import me.rerere.rikkahub.ui.components.richtext.LocalStreamFx
import me.rerere.rikkahub.ui.components.richtext.LocalStreamTail
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.components.ui.FlatStepsMarkerSize
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.extractThinkingTitle
import kotlin.time.Clock
import kotlin.time.Duration

enum class ReasoningCardState(val expanded: Boolean) {
    Collapsed(false),
    Preview(true),
    Expanded(true),
}

@Stable
private class ReasoningState(
    initialDuration: Duration,
) {
    var expandState by mutableStateOf(ReasoningCardState.Collapsed)
    var duration by mutableStateOf(initialDuration)

    fun onExpandedChange(nextExpanded: Boolean, loading: Boolean) {
        expandState = if (loading) {
            if (nextExpanded) ReasoningCardState.Expanded else ReasoningCardState.Preview
        } else {
            if (nextExpanded) ReasoningCardState.Expanded else ReasoningCardState.Collapsed
        }
    }
}

@Composable
private fun rememberReasoningState(reasoning: UIMessagePart.Reasoning, interrupted: Boolean = false): Pair<ReasoningState, Boolean> {
    val settings = LocalSettings.current
    // Thinking a stopped or failed reply never finished is not still running.
    val loading = reasoning.finishedAt == null && !interrupted

    val state = remember(reasoning.createdAt) {
        ReasoningState(
            initialDuration = reasoning.finishedAt?.let { it - reasoning.createdAt }
                ?: (Clock.System.now() - reasoning.createdAt)
        )
    }

    // The preview follows the thinking by layout, not by scrolling: it is a window anchored on the
    // newest line (GlideViewport), so there is nothing to sample or scroll here. It used to be a
    // scroll box that jumped a full line every 120 ms sample.
    LaunchedEffect(loading) {
        if (loading && !state.expandState.expanded && settings.displaySetting.showThinkingContent) {
            state.expandState = ReasoningCardState.Preview
        }
    }

    LaunchedEffect(loading) {
        if (!loading) {
            if (state.expandState.expanded) {
                state.expandState = if (settings.displaySetting.autoCloseThinking)
                    ReasoningCardState.Collapsed
                else
                    ReasoningCardState.Expanded
            }
        }
    }

    // This loop used to run whenever `loading` was true. `loading` comes
    // from collectAsStateWithLifecycle, which FREEZES while the app is backgrounded, so a reply
    // that was streaming when the user switched away kept this composition ticking 10x/s with no
    // visible consumer. repeatOnLifecycle(STARTED) suspends it until the UI is actually visible.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(loading, lifecycleOwner) {
        if (loading) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    state.duration = (reasoning.finishedAt ?: Clock.System.now()) - reasoning.createdAt
                    // Rendered at 0.1 s granularity; 50 ms was 2x the display and 20x any
                    // perceptible change (L07-P8).
                    delay(100)
                }
            }
        }
    }

    return state to loading
}

/** The tallest the live thinking preview gets. */
internal val ReasoningPreviewMaxHeight: Dp = 120.dp

/** How far the oldest lines fade out under the preview's top edge. */
private val ReasoningPreviewFade: Dp = 28.dp

@Composable
private fun ReasoningContent(
    reasoning: UIMessagePart.Reasoning,
    assistant: Assistant?,
    expandState: ReasoningCardState,
    loading: Boolean,
    onOpen: () -> Unit,
) {
    val isPreview = expandState == ReasoningCardState.Preview
    // The reply's face, smaller and quieter; it follows the chat's text size like the reply does.
    val fontSizeRatio = LocalSettings.current.displaySetting.fontSizeRatio
    val reasoningTextStyle = MaterialTheme.typography.bodySmall.copy(
        fontFamily = LocalTextStyle.current.fontFamily,
        fontSize = 13.5.sp * fontSizeRatio,
        lineHeight = 20.sp * fontSizeRatio,
    )
    val thoughtInk = MaterialTheme.colorScheme.onSurfaceVariant
    val reasoningContent = @Composable {
        // Memoize per text + regexes like the answer-text sibling; the
        // reasoning step recomposes per streamed chunk, so this re-folded the whole
        // growing thinking text on every token.
        val displayReasoning = remember(reasoning.reasoning, assistant?.regexes) {
            reasoning.reasoning.replaceRegexes(
                assistant = assistant,
                scope = AssistantAffectScope.ASSISTANT,
                visual = true,
            )
        }
        // Thinking grows at the same steady pace as the answer (it used to land in bursts).
        val paced = rememberPacedText(displayReasoning, streaming = loading)
        CompositionLocalProvider(
            LocalStreamTail provides paced.tail,
            LocalStreamFx provides paced.fx,
            // Code in the thinking gets the same live view as code in the answer.
            LocalReplyStreaming provides loading,
            // Thinking reads as faded serif under its line, a step back from the answer.
            LocalContentColor provides thoughtInk,
        ) {
            MarkdownBlock(
                content = paced.text,
                style = reasoningTextStyle,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    // One body for both shapes, like the answer text: when the thinking finishes, the rendered text
    // moves into the selection container instead of being parsed and laid out again.
    val body = remember { movableContentOf { content: @Composable () -> Unit -> content() } }
    val openLabel = stringResource(R.string.code_block_expand)
    // The preview is a window on the newest lines: as thinking grows the older lines glide up under
    // a fade and the newest line slides in at the bottom (it used to scroll, a line at a time).
    // Nothing scrolls inside it any more; a tap opens the whole thinking in place, which is where
    // the reader goes to read back (and a drag on it moves the chat).
    GlideViewport(
        maxHeight = if (isPreview) ReasoningPreviewMaxHeight else Dp.Infinity,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("reasoning_preview")
            .then(
                if (isPreview) {
                    Modifier.clickable(
                        interactionSource = null,
                        indication = null,
                        onClickLabel = openLabel,
                        role = Role.Button,
                        onClick = onOpen,
                    )
                } else {
                    Modifier
                }
            ),
        // Only the preview follows the newest end; opened, the thinking reads from its start even
        // where the space around it is bounded.
        anchorEnd = isPreview,
        mode = isPreview,
        topFade = if (isPreview) ReasoningPreviewFade else 0.dp,
    ) {
        // 流式生成期间不启用 SelectionContainer，避免 selectable 列表并发修改导致的
        // ConcurrentModificationException（详见 ChatMessage.kt 文本块同样处理）。
        if (loading) {
            body(reasoningContent)
        } else {
            SelectionContainer {
                body(reasoningContent)
            }
        }
    }
}

@Composable
fun ChainOfThoughtScope.ChatMessageReasoningStep(
    reasoning: UIMessagePart.Reasoning,
    model: Model?,
    assistant: Assistant?,
    fadeHeight: Float = 64f,
    collapsedAdaptiveWidth: Boolean = false,
    /** The reply ended while this thinking was still open (stopped or failed). */
    interrupted: Boolean = false,
) {
    val (state, loading) = rememberReasoningState(reasoning, interrupted)
    val thinkingTitle = remember(reasoning.reasoning) { reasoning.reasoning.extractThinkingTitle() }
    // One line in the steps line's grammar: a dot, quiet sans words, a chevron. "Thought for 12 s"
    // once done; while it thinks, its newest title (or "Thinking") and the seconds so far.
    val lineStyle = MaterialTheme.typography.labelLarge
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    // The clock ticks every 100 ms; the line only changes once a second.
    val elapsedSeconds by remember(state) { derivedStateOf { state.duration.inWholeSeconds } }

    ControlledChainOfThoughtStep(
        expanded = state.expandState == ReasoningCardState.Expanded,
        onExpandedChange = { state.onExpandedChange(it, loading) },
        icon = { ThinkingDot(pulsing = loading) },
        label = {
            when {
                interrupted -> Text(
                    text = stringResource(R.string.chat_reasoning_interrupted),
                    style = lineStyle,
                    color = muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                loading && thinkingTitle != null -> ReasoningTitle(title = thinkingTitle, style = lineStyle, color = muted)

                loading -> Text(
                    text = stringResource(R.string.chat_steps_thinking),
                    style = lineStyle,
                    color = muted,
                    maxLines = 1,
                    modifier = Modifier.shimmer(isLoading = true),
                )

                else -> Text(
                    // The finished thought's own span, not the clock's last 100 ms tick.
                    text = thoughtForLabel(reasoning.finishedAt?.let { it - reasoning.createdAt } ?: state.duration),
                    style = lineStyle,
                    color = muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        extra = {
            if (loading && elapsedSeconds >= 1) {
                Text(
                    text = stringResource(R.string.chat_thinking_elapsed, elapsedSeconds.toString()),
                    style = lineStyle.copy(fontFeatureSettings = "tnum"),
                    color = muted.copy(alpha = 0.7f),
                    maxLines = 1,
                )
            }
        },
        collapsedAdaptiveWidth = collapsedAdaptiveWidth,
        contentVisible = state.expandState != ReasoningCardState.Collapsed,
        content = {
            ReasoningContent(
                reasoning = reasoning,
                assistant = assistant,
                expandState = state.expandState,
                loading = loading,
                onOpen = { state.onExpandedChange(true, loading) },
            )
        },
    )
}


@Composable
private fun ReasoningTitle(title: String, style: TextStyle, color: Color) {
    val reducedMotion = rememberReducedMotion()
    AnimatedContent(
        targetState = title,
        transitionSpec = {
            if (reducedMotion) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                (slideInVertically { height -> height } + fadeIn()).togetherWith(
                    slideOutVertically { height -> -height } + fadeOut()
                )
            }
        },
        label = "thinkingTitle",
    ) {
        Text(
            text = it,
            style = style,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.shimmer(true),
        )
    }
}

/** The thinking line's dot: the steps line's terracotta dot, breathing while it still thinks. */
@Composable
private fun ThinkingDot(pulsing: Boolean) {
    val reducedMotion = rememberReducedMotion()
    val pulse = if (pulsing && !reducedMotion) {
        rememberInfiniteTransition(label = "thinkingDot").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
            label = "thinkingDotPulse",
        )
    } else {
        null
    }
    Box(
        modifier = Modifier
            .graphicsLayer {
                val p = pulse?.value
                if (p != null) {
                    val scale = 0.85f + 0.3f * p
                    scaleX = scale
                    scaleY = scale
                    alpha = 0.6f + 0.4f * p
                }
            }
            .size(FlatStepsMarkerSize)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
    )
}

/** Whole minutes and seconds of a thought, never under one second ("Thought for 0 s" reads wrong). */
internal fun thinkingDurationParts(duration: Duration): Pair<Int, Int> {
    val total = ((duration.inWholeMilliseconds + 500) / 1000).coerceAtLeast(1L)
    return (total / 60).toInt() to (total % 60).toInt()
}

@Composable
private fun thoughtForLabel(duration: Duration): String {
    val (minutes, seconds) = thinkingDurationParts(duration)
    return if (minutes == 0) {
        // A float, as every locale's copy of this string formats one.
        stringResource(R.string.deep_thinking_seconds, seconds.toFloat())
    } else {
        stringResource(R.string.deep_thinking_minutes, minutes.toString(), seconds.toString())
    }
}

