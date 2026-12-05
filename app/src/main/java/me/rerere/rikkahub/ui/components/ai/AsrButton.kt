package me.rerere.rikkahub.ui.components.ai

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.material3.HorizontalDivider
import me.rerere.asr.ASRState
import me.rerere.asr.MicLanguage
import me.rerere.rikkahub.R
import me.rerere.asr.ASRStatus
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Voice
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.theme.appSurfaces

private enum class AsrDisplayState {
    Idle, Connecting, Active
}

@Composable
internal fun AsrButton(
    state: ASRState,
    onClick: () -> Unit,
    /** Long-press opens [MicMenu]: continuous voice mode and the mic's language. */
    onLongClick: (() -> Unit)? = null,
) {
    val isIdle = state.status == ASRStatus.Idle
    val targetContainerColor = when (state.status) {
        ASRStatus.Idle -> Color.Transparent
        ASRStatus.Connecting -> MaterialTheme.colorScheme.secondaryContainer
        ASRStatus.Listening -> MaterialTheme.colorScheme.primaryContainer
        ASRStatus.Stopping -> MaterialTheme.colorScheme.tertiaryContainer
        ASRStatus.Error -> MaterialTheme.colorScheme.errorContainer
    }
    val targetContentColor = when (state.status) {
        ASRStatus.Idle -> LocalContentColor.current
        ASRStatus.Connecting -> MaterialTheme.colorScheme.onSecondaryContainer
        ASRStatus.Listening -> MaterialTheme.colorScheme.onPrimaryContainer
        ASRStatus.Stopping -> MaterialTheme.colorScheme.onTertiaryContainer
        ASRStatus.Error -> MaterialTheme.colorScheme.onErrorContainer
    }
    val containerColor by animateColorAsState(
        targetValue = targetContainerColor,
        animationSpec = tween(300),
        label = "asr_container"
    )
    val contentColor by animateColorAsState(
        targetValue = targetContentColor,
        animationSpec = tween(300),
        label = "asr_content"
    )

    val displayState = when (state.status) {
        ASRStatus.Idle, ASRStatus.Error -> AsrDisplayState.Idle
        ASRStatus.Connecting -> AsrDisplayState.Connecting
        ASRStatus.Listening, ASRStatus.Stopping -> AsrDisplayState.Active
    }

    val micStateText = androidx.compose.ui.res.stringResource(
        if (isIdle) R.string.asr_state_idle else R.string.asr_state_listening,
    )
    Surface(
        // 36dp dictation target did not meet the codebase's own 48dp rule.
        // combinedClickable carries tap + long-press (voice mode).
        modifier = Modifier
            .height(48.dp)
            .widthIn(min = 48.dp)
            .animateContentSize(animationSpec = MotionScheme.expressive().defaultSpatialSpec())
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = androidx.compose.ui.res.stringResource(R.string.asr_button_long_press_label),
            )
            // TalkBack hears whether the mic is listening, not only what it is.
            .semantics {
                stateDescription = micStateText
            },
        shape = CircleShape,
        color = containerColor,
    ) {
        AnimatedContent(
            targetState = displayState,
            transitionSpec = {
                (fadeIn(tween(200)) togetherWith fadeOut(tween(200)))
                    .using(SizeTransform(clip = false))
            },
            label = "asr_content_switch"
        ) { display ->
            when (display) {
                AsrDisplayState.Idle -> {
                    // A 40dp raised disc like "+" and send beside it.
                    Box(
                        modifier = Modifier.size(48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .background(MaterialTheme.appSurfaces.raised, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = HugeIcons.Mic01,
                                contentDescription = stringResource(R.string.asr_button_content_description),
                                tint = contentColor,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                AsrDisplayState.Connecting -> {
                    Box(
                        modifier = Modifier.size(36.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        val infiniteTransition = rememberInfiniteTransition(label = "asr_pulse")
                        val scale by infiniteTransition.animateFloat(
                            initialValue = 0.8f,
                            targetValue = 1.2f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(600, easing = LinearEasing),
                                repeatMode = RepeatMode.Reverse
                            ),
                            label = "asr_pulse_scale"
                        )
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .scale(scale)
                                .clip(CircleShape)
                                .background(contentColor)
                        )
                    }
                }

                AsrDisplayState.Active -> {
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AudioLevelDots(
                            amplitudes = state.amplitudes,
                            color = contentColor,
                        )
                        Text(
                            text = stringResource(R.string.asr_button_stop),
                            color = contentColor,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioLevelDots(
    amplitudes: List<Float>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val recent = amplitudes.takeLast(3)
    val values = when {
        recent.size >= 3 -> recent
        recent.size == 2 -> listOf(recent[0] * 0.6f, recent[1], recent[1] * 0.8f)
        recent.size == 1 -> listOf(recent[0] * 0.5f, recent[0], recent[0] * 0.7f)
        else -> listOf(0f, 0f, 0f)
    }

    val barWidth = 3.5.dp
    val minHeight = 4.dp
    val maxHeight = 16.dp

    Row(
        modifier = modifier.height(maxHeight),
        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        values.forEachIndexed { index, amp ->
            val animatedAmp by animateFloatAsState(
                targetValue = amp.coerceIn(0f, 1f),
                animationSpec = spring(
                    dampingRatio = 0.6f,
                    stiffness = 400f,
                ),
                label = "bar_$index"
            )
            val barHeight = minHeight + (maxHeight - minHeight) * animatedAmp
            Box(
                modifier = Modifier
                    .width(barWidth)
                    .height(barHeight)
                    .clip(RoundedCornerShape(barWidth / 2))
                    .background(color)
            )
        }
    }
}

/**
 * The mic's long-press menu: voice mode (when the page has it), then the mic's language for this
 * assistant, the current one ticked. Language names are shown in their own language.
 */
@Composable
internal fun MicMenu(
    expanded: Boolean,
    current: String,
    onDismissRequest: () -> Unit,
    onStartVoiceMode: (() -> Unit)?,
    onPickLanguage: (String) -> Unit,
) {
    AppDropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest) {
        if (onStartVoiceMode != null) {
            AppMenuItem(
                text = { Text(stringResource(R.string.chat_page_voice_title)) },
                leadingIcon = { Icon(HugeIcons.Voice, contentDescription = null) },
                onClick = {
                    onDismissRequest()
                    onStartVoiceMode()
                },
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        }
        Text(
            text = stringResource(R.string.mic_language_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
        (listOf(MicLanguage.PHONE) + MicLanguage.CHOICES).forEach { code ->
            AppMenuItem(
                text = { Text(stringResource(micLanguageLabel(code))) },
                leadingIcon = {
                    if (code == MicLanguage.normalize(current)) Icon(HugeIcons.Tick01, contentDescription = null)
                },
                onClick = {
                    onDismissRequest()
                    onPickLanguage(code)
                },
            )
        }
    }
}

internal fun micLanguageLabel(code: String): Int = when (code) {
    "en" -> R.string.mic_language_en
    "az" -> R.string.mic_language_az
    "ru" -> R.string.mic_language_ru
    else -> R.string.mic_language_phone
}
