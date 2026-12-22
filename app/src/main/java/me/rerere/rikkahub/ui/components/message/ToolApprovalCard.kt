package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.appSurfaces
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics

/**
 * A tool waiting for the owner's go-ahead: the one card in the chat that waits on him, so it looks
 * like it. A terracotta rail runs down its leading edge and breathes slowly while it waits (still
 * with reduced motion); the tool's icon leads a plain title, then one line of detail and any
 * warning [notes]. Allow and Deny sit side by side at equal width; the grants ("Allow in this
 * chat", "Always") follow as quiet words, so the answers never wrap into ragged rows. "Always"
 * shows only when the policy lets this tool be always-allowed; Deny opens the caller's reason dialog.
 */
@Composable
internal fun ToolApprovalCard(
    title: String,
    detail: String?,
    allowAlways: Boolean,
    enabled: Boolean,
    onAllow: () -> Unit,
    onAllowChat: () -> Unit,
    onAlways: () -> Unit,
    onDeny: () -> Unit,
    modifier: Modifier = Modifier,
    allowChatLabel: String = stringResource(R.string.tool_approval_allow_chat),
    /** False for a tool a chat grant does not cover (its approval depends on each call's arguments). */
    allowChat: Boolean = true,
    /**
     * A risky shell call: Allow becomes a one-second hold, so it cannot be tapped through in
     * passing. TalkBack still reaches it as a plain action.
     */
    holdToAllow: Boolean = false,
    /** The grant answers a risky call too ("Allow <host> for this task", C1): it is a hold as well. */
    holdToAllowChat: Boolean = false,
    /** The tool's icon, shown before the title. */
    icon: ImageVector? = null,
    notes: @Composable ColumnScope.() -> Unit = {},
) {
    val haptics = rememberAppHaptics()
    val reducedMotion = rememberReducedMotion()
    // The rail breathes while the card waits; once an answer is in flight it holds still.
    val waiting = enabled
    val breath = if (waiting && !reducedMotion) {
        rememberInfiniteTransition(label = "approvalRail").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(APPROVAL_BREATH_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "approvalRailBreath",
        )
    } else {
        null
    }
    val shape = MaterialTheme.shapes.large
    val railColor = MaterialTheme.colorScheme.primary
    AppCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("tool_approval_card")
            .approvalRail(color = railColor, shape = shape, waiting = waiting, breath = { breath?.value }),
        shape = shape,
        contentPadding = PaddingValues(start = 18.dp, end = 14.dp, top = 14.dp, bottom = 8.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.appSurfaces.raised),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = railColor,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    // Room for a whole sentence: a message's text stands in it.
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail != null) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        // Room for the arguments the line names; one line hid all but the first.
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        notes()
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (holdToAllow) {
                HoldToConfirmButton(
                    label = stringResource(R.string.tool_approval_hold_to_allow),
                    enabled = enabled,
                    onConfirm = { haptics.confirm(); onAllow() },
                    modifier = Modifier.weight(1f),
                )
            } else {
                AppPrimaryButton(
                    onClick = { haptics.confirm(); onAllow() },
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.tool_approval_allow), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            AppSecondaryButton(
                onClick = { haptics.reject(); onDeny() },
                enabled = enabled,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.chat_message_tool_deny), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (allowChat || allowAlways) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (allowChat && holdToAllowChat) {
                    HoldToConfirmButton(
                        label = allowChatLabel,
                        enabled = enabled,
                        onConfirm = { haptics.confirm(); onAllowChat() },
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                } else if (allowChat) {
                    AppQuietButton(onClick = { haptics.confirm(); onAllowChat() }, enabled = enabled) {
                        Text(allowChatLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (allowChat && allowAlways) {
                    Text(
                        text = "·",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                }
                if (allowAlways) {
                    AppQuietButton(onClick = { haptics.confirm(); onAlways() }, enabled = enabled) {
                        Text(stringResource(R.string.tool_approval_always), maxLines = 1)
                    }
                }
            }
        } else {
            Spacer(Modifier.height(6.dp))
        }
    }
}

/** One slow breath of the waiting card's rail, in and out. */
private const val APPROVAL_BREATH_MS = 1_600

/**
 * The waiting card's rail: a 3dp bar in [color] down the leading edge, clipped to the card's
 * [shape], with a soft glow beside it. While [waiting] its strength follows [breath] (0..1, null
 * for still), read in the draw phase so a breath redraws without recomposing.
 */
private fun Modifier.approvalRail(color: Color, shape: Shape, waiting: Boolean, breath: () -> Float?): Modifier =
    drawWithCache {
        val clip = Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
        val railWidth = 3.dp.toPx()
        val glowWidth = 28.dp.toPx()
        val rtl = layoutDirection == LayoutDirection.Rtl
        onDrawWithContent {
            drawContent()
            val p = breath() ?: 0.5f
            clipPath(clip) {
                if (waiting) {
                    val glow = color.copy(alpha = 0.05f + 0.09f * p)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = if (rtl) listOf(Color.Transparent, glow) else listOf(glow, Color.Transparent),
                            startX = if (rtl) size.width - glowWidth else 0f,
                            endX = if (rtl) size.width else glowWidth,
                        ),
                        topLeft = Offset(if (rtl) size.width - glowWidth else 0f, 0f),
                        size = Size(glowWidth, size.height),
                    )
                }
                drawRect(
                    color = color.copy(alpha = if (waiting) 0.65f + 0.35f * p else 0.45f),
                    topLeft = Offset(if (rtl) size.width - railWidth else 0f, 0f),
                    size = Size(railWidth, size.height),
                )
            }
        }
    }

/** U2 - the picture of where a screen call will land, taken when it asked; nothing when there is none. */
@Composable
internal fun ApprovalCropImage(toolCallId: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val file = androidx.compose.runtime.produceState<java.io.File?>(null, toolCallId) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            me.rerere.rikkahub.service.ApprovalCrops.fileFor(context, toolCallId)
        }
    }.value ?: return
    me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage(
        model = android.net.Uri.fromFile(file).toString(),
        contentDescription = stringResource(R.string.tool_approval_picture),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 180.dp)
            .clip(MaterialTheme.shapes.medium),
    )
}

/** Fills while held; confirms only after [HOLD_MS] of continuous pressure. */
@Composable
private fun HoldToConfirmButton(label: String, enabled: Boolean, onConfirm: () -> Unit, modifier: Modifier = Modifier) {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val fill = MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
    Box(
        // The same pill and height as the Deny beside it.
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = 40.dp)
            .clip(ButtonDefaults.shape)
            .background(MaterialTheme.colorScheme.errorContainer)
            .drawBehind { drawRect(fill, size = size.copy(width = size.width * progress.value)) }
            // One node, like the kit buttons beside it: the label belongs to the button that holds
            // the action (it was a separate node, so TalkBack and lookups found the words, not the button).
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick(label = label) {
                    if (enabled) onConfirm()
                    enabled
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(onPress = {
                    var confirmed = false
                    val hold = scope.launch {
                        holdThenConfirm(
                            holdMs = HOLD_MS.toLong(),
                            animateFill = { progress.animateTo(1f, tween(HOLD_MS, easing = LinearEasing)) },
                            onConfirm = {
                                confirmed = true
                                onConfirm()
                            },
                        )
                    }
                    tryAwaitRelease()
                    if (!confirmed) {
                        hold.cancel()
                        scope.launch { progress.snapTo(0f) }
                    }
                })
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            label,
            color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val HOLD_MS = 1_000

/**
 * The hold's clock: [onConfirm] runs once [holdMs] of real time has passed, whatever the fill
 * animation does. With the phone's animations off a tween ends on its first frame, so timing the
 * hold by the animation turned it into a plain tap.
 */
internal suspend fun holdThenConfirm(holdMs: Long, animateFill: suspend () -> Unit, onConfirm: () -> Unit) {
    coroutineScope {
        launch { animateFill() }
        delay(holdMs)
        onConfirm()
    }
}
