package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.openUrl

/**
 * Research upgrade R3.4 - a tapped citation opens this instead of the page: the source, its date,
 * and the exact words the claim rests on, each linking straight to that passage on the page.
 */
@Composable
fun CitationSheet(source: CitationSource, onDismissRequest: () -> Unit) {
    val context = LocalContext.current
    AppBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        CitationSheetContent(
            source = source,
            onOpen = { url -> context.openUrl(url) },
        )
    }
}

@Composable
internal fun CitationSheetContent(source: CitationSource, onOpen: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Favicon(url = source.url, modifier = Modifier.size(24.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = source.title.ifBlank { source.domain },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 3,
                )
                Text(
                    text = listOfNotNull(source.domain.takeIf { it.isNotBlank() }, source.published).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (source.quotes.isNotEmpty()) {
            Text(
                text = stringResource(R.string.citation_quotes_header),
                style = MaterialTheme.typography.labelLarge,
            )
            source.quotes.forEach { quote ->
                AppCard(
                    onClick = { onOpen(textFragmentUrl(source.url, quote)) },
                    color = MaterialTheme.appSurfaces.raised,
                    shape = MaterialTheme.shapes.medium,
                    contentPadding = PaddingValues(12.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = "“${quote.take(QUOTE_SHOWN_CHARS)}”", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = stringResource(R.string.citation_open_passage),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        } else {
            source.snippet?.let {
                Text(
                    text = it.take(QUOTE_SHOWN_CHARS),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(R.string.citation_no_quote),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AppSecondaryButton(onClick = { onOpen(source.url) }) {
            Text(stringResource(R.string.citation_open_page))
        }
    }
}

private const val QUOTE_SHOWN_CHARS = 600
