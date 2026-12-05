package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.theme.appSurfaces

/** The favicon's size and the gap after it, inside the pill. */
private const val CITATION_ICON_SP = 12f
private const val CITATION_ICON_GAP_SP = 4f

/** Inline placeholder width for a citation chip showing [domain], with its favicon. */
internal fun citationChipWidth(domain: String): TextUnit =
    (domain.length * 6.6f + 18f + CITATION_ICON_SP + CITATION_ICON_GAP_SP).coerceIn(56f, 184f).sp

/**
 * The source pill inside a reply: the site's icon and name, small and neutral on the raised fill.
 * Ten citations used to be ten terracotta pills competing with the sentence; the accent now stays
 * for the one thing that waits on the owner.
 */
@Composable
internal fun CitationChip(domain: String, onClick: () -> Unit) {
    val surfaces = MaterialTheme.appSurfaces
    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 2.dp)
            .clip(CircleShape)
            .background(surfaces.raised)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(CITATION_ICON_GAP_SP.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // A domain that is not a host (an unverified mark) falls back to the link glyph.
        Favicon(
            url = "https://$domain",
            modifier = Modifier.size(CITATION_ICON_SP.dp),
            shape = CircleShape,
        )
        Text(
            text = domain,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // labelSmall is 11sp on the type scale; the line height is tightened to the inline slot.
            style = MaterialTheme.typography.labelSmall.copy(
                lineHeight = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        )
    }
}
