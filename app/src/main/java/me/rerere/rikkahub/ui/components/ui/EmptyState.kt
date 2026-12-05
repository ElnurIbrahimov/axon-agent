package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.AppSpacing
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.theme.contentTitle

/**
 * What a page shows before it has anything: the page's icon in a soft tinted circle, one short
 * serif line, a sans [detail] of a line or two, and, optionally, the one action that fills the
 * page. A [text] written as one long message (a headline sentence followed by instructions) is
 * split at its first sentence, so it never reads as a paragraph of display serif.
 */
@Composable
fun EmptyState(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    detail: String? = null,
) {
    val surfaces = MaterialTheme.appSurfaces
    val (title, rest) = remember(text, detail) {
        if (detail != null) text to detail else splitEmptyStateText(text)
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(surfaces.accentContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = surfaces.onAccentContainer,
            )
        }
        Spacer(Modifier.height(AppSpacing.l))
        Text(
            text = title,
            style = MaterialTheme.typography.contentTitle,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 320.dp),
        )
        if (rest != null) {
            Spacer(Modifier.height(AppSpacing.s))
            Text(
                text = rest,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 300.dp),
            )
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(AppSpacing.xl))
            AppSecondaryButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

/** A headline longer than this is split; a short line stays whole. */
private const val SHORT_LINE = 48

private val SENTENCE_BREAKS = listOf(". ", "! ", "? ", " - ", " — ", "。", "！", "？")

/**
 * Splits one long empty-state message into its first sentence (the serif line) and the rest
 * (the sans detail). A message that is already short, or has no sentence break early enough,
 * stays whole. The detail starts with a capital after a dash.
 */
internal fun splitEmptyStateText(text: String): Pair<String, String?> {
    val message = text.trim()
    if (message.length <= SHORT_LINE) return message to null
    val (at, mark) = SENTENCE_BREAKS
        .mapNotNull { mark -> message.indexOf(mark).takeIf { it > 0 }?.let { it to mark } }
        .minByOrNull { it.first }
        ?: return message to null
    val keepsMark = mark.trim() in setOf(".", "!", "?", "。", "！", "？")
    val head = (if (keepsMark) message.substring(0, at + mark.trimEnd().length) else message.substring(0, at)).trim()
    val tail = message.substring(at + mark.length).trim()
    if (head.isEmpty() || tail.isEmpty() || head.length > SHORT_LINE * 2) return message to null
    return head to tail.replaceFirstChar { it.uppercaseChar() }
}
