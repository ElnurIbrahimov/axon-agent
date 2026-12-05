package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion

@Composable
fun ChatMessageBranchSelector(
    node: MessageNode,
    modifier: Modifier = Modifier,
    /** False while a reply streams: switching branches then cut the reply off mid-write. */
    enabled: Boolean = true,
    onUpdate: (MessageNode) -> Unit,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (node.messages.size > 1) {
            val actionColor = MaterialTheme.colorScheme.onSurfaceVariant
            val haptics = rememberAppHaptics()

            Icon(
                imageVector = HugeIcons.ArrowLeft01,
                contentDescription = stringResource(R.string.accessibility_previous_branch),
                modifier = Modifier
                    .clip(CircleShape)
                    .alpha(if (!enabled || node.selectIndex == 0) 0.5f else 1f)
                    .clickable(
                        enabled = enabled && node.selectIndex > 0,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = LocalIndication.current,
                        onClick = {
                            if (node.selectIndex > 0) {
                                haptics.tick()
                                onUpdate(
                                    node.copy(
                                        selectIndex = node.selectIndex - 1
                                    )
                                )
                            }
                        }
                    )
                    .minimumInteractiveComponentSize()
                    .padding(8.dp)
                    .size(16.dp),
                tint = actionColor
            )

            VersionDots(
                index = node.selectIndex.coerceIn(0, node.messages.lastIndex),
                count = node.messages.size,
                color = actionColor,
            )

            Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = stringResource(R.string.accessibility_next_branch),
                modifier = Modifier
                    .clip(CircleShape)
                    .alpha(if (!enabled || node.selectIndex == node.messages.lastIndex) 0.5f else 1f)
                    .clickable(
                        enabled = enabled && node.selectIndex < node.messages.lastIndex,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = LocalIndication.current,
                        onClick = {
                            if (node.selectIndex < node.messages.lastIndex) {
                                haptics.tick()
                                onUpdate(
                                    node.copy(
                                        selectIndex = node.selectIndex + 1
                                    )
                                )
                            }
                        }
                    )
                    .minimumInteractiveComponentSize()
                    .padding(8.dp)
                    .size(16.dp),
                tint = actionColor
            )
        }
    }
}

/** Dots stand for the versions while there are few enough to count at a glance. */
internal fun versionDotsShown(count: Int): Boolean = count in 2..MAX_VERSION_DOTS

/**
 * Where this version sits among the others, as dots: the current one is a short pill in ink, the
 * rest quiet dots. Past [MAX_VERSION_DOTS] it falls back to "3/9". Read out as "Version 2 of 3".
 */
@Composable
private fun VersionDots(index: Int, count: Int, color: Color) {
    val description = stringResource(R.string.chat_message_version_of, index + 1, count)
    if (!versionDotsShown(count)) {
        Text(
            text = "${index + 1}/$count",
            style = MaterialTheme.typography.bodySmall,
            color = color,
            modifier = Modifier.clearAndSetSemantics { contentDescription = description },
        )
        return
    }
    val reducedMotion = rememberReducedMotion()
    val ink = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier.clearAndSetSemantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(count) { dot ->
            val current = dot == index
            val width by animateDpAsState(
                targetValue = if (current) 14.dp else 6.dp,
                animationSpec = if (reducedMotion) snap() else spring(stiffness = Spring.StiffnessMediumLow),
                label = "versionDotWidth",
            )
            val tint by animateColorAsState(
                targetValue = if (current) ink else color.copy(alpha = 0.4f),
                animationSpec = if (reducedMotion) snap() else spring(stiffness = Spring.StiffnessMediumLow),
                label = "versionDotTint",
            )
            Box(
                modifier = Modifier
                    .width(width)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(tint),
            )
        }
    }
}

private const val MAX_VERSION_DOTS = 6
