package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.AppSpacing

object AppSectionHeaderDefaults {
    /**
     * The header's left inset inside the page margin: the inset of the text in the cards below
     * (AppCardGroup's title uses the same), so a header lines up with what it heads.
     */
    val Inset = AppSpacing.l
}

/**
 * The one section header: a quiet sans label in the secondary colour, inset to line up with the
 * text in the cards below, announced as a heading. [trailing] holds an optional action ("See
 * all", "+ New") at the end of the line.
 */
@Composable
fun AppSectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (trailing != null) 48.dp else 0.dp)
            .padding(
                start = AppSectionHeaderDefaults.Inset,
                end = if (trailing != null) 0.dp else AppSectionHeaderDefaults.Inset,
                top = AppSpacing.s,
                bottom = if (trailing != null) 0.dp else AppSpacing.s,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        if (trailing != null) {
            Box(contentAlignment = Alignment.CenterEnd) { trailing() }
        }
    }
}
