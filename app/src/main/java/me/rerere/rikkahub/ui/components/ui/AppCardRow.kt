package me.rerere.rikkahub.ui.components.ui
import me.rerere.rikkahub.ui.hooks.recordTapOrigin
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.modifier.pressScale
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01

/**
 * A settings row: a plain 24dp outline icon, the title, a grey second line (the [status] value
 * when there is one, else the [subtitle]), then a chevron (when it opens something) or a switch
 * (when [checked] is set; tapping anywhere on the row flips it). [tint] is kept for callers and
 * draws nothing.
 */
@Composable
fun AppCardRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    @Suppress("UNUSED_PARAMETER") tint: Int = 0,
    status: String? = null,
    onClick: (() -> Unit)? = null,
    checked: Boolean? = null,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    destructive: Boolean = false,
    enabled: Boolean = true,
    /** Something here needs a look: a red dot and a red status line. */
    alert: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val haptics = rememberAppHaptics()
    val rowClick: (() -> Unit)? = if (checked != null && onCheckedChange != null) {
        {
            haptics.toggle(!checked)
            onCheckedChange(!checked)
        }
    } else {
        onClick
    }
    val alpha = if (enabled) 1f else 0.38f
    val rowInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .settingsHighlight(title)
            .then(if (rowClick != null) Modifier.recordTapOrigin() else Modifier)
            .then(if (rowClick != null) Modifier.pressScale(rowInteraction) else Modifier)
            .fillMaxWidth()
            .then(
                if (checked != null && onCheckedChange != null) {
                    // TalkBack reads the row as one switch ("on/off, double-tap to toggle")
                    // instead of a button plus a second, separate switch.
                    Modifier.toggleable(
                        value = checked,
                        interactionSource = rowInteraction,
                        indication = LocalIndication.current,
                        enabled = enabled,
                        role = androidx.compose.ui.semantics.Role.Switch,
                        onValueChange = { next ->
                            haptics.toggle(next)
                            onCheckedChange(next)
                        },
                    )
                } else if (rowClick != null) {
                    Modifier.clickable(
                        interactionSource = rowInteraction,
                        indication = LocalIndication.current,
                        enabled = enabled,
                        onClick = rowClick,
                    )
                } else {
                    Modifier
                }
            )
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (icon != null) AppRowIcon(icon = icon, destructive = destructive, enabled = enabled)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = (if (destructive) colors.error else colors.onSurface).copy(alpha = alpha),
            )
            // The status wins over the subtitle: one grey line under the title.
            val secondLine = status ?: subtitle
            if (secondLine != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (alert) {
                        Box(
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .size(7.dp)
                                .background(colors.error, androidx.compose.foundation.shape.CircleShape),
                        )
                    }
                    Text(
                        text = secondLine,
                        style = MaterialTheme.typography.bodyMedium,
                        color = (if (alert) colors.error else colors.onSurfaceVariant).copy(alpha = alpha),
                        maxLines = if (status != null) 1 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        when {
            // The kit Switch ticks on and off itself, the same tick the row tap gives.
            checked != null -> Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = enabled,
                // The row carries the switch's meaning; this one is not a second stop.
                modifier = if (onCheckedChange != null) {
                    Modifier.clearAndSetSemantics { }
                } else {
                    Modifier
                },
            )
            onClick != null -> Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** The size of [AppRowIcon]. */
internal val AppRowIconSize = 24.dp

/**
 * The row's plain 24dp outline icon in the text colour (the error colour when [destructive]).
 * Free-form rows (item) use it too when they share a card with kit rows, so the icons in one
 * card match. [tint] is kept for callers and draws nothing.
 */
@Composable
internal fun AppRowIcon(
    icon: ImageVector,
    @Suppress("UNUSED_PARAMETER") tint: Int = 0,
    destructive: Boolean = false,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = (if (destructive) colors.error else colors.onSurface).copy(alpha = if (enabled) 1f else 0.38f),
        modifier = Modifier.size(AppRowIconSize),
    )
}
