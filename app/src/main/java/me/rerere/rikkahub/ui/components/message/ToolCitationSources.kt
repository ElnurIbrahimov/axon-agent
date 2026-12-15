package me.rerere.rikkahub.ui.components.message

import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.HugeIcons
import androidx.compose.foundation.layout.Box
import me.rerere.rikkahub.ui.components.ui.FaviconRow
import me.rerere.rikkahub.ui.components.ui.Favicon
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet

/**
 * One authoritative row per tool-produced source, keyed by the exact opaque citation id.
 * Provider UrlCitation annotations are a different data source and are not merged here.
 */
internal data class ToolCitationSource(
    val id: String,
    val title: String,
    val url: String,
    val host: String,
)

/** How many times the tool sources were collected (tests check a streamed answer does not redo it). */
internal var toolSourceCollections = 0
    private set

/**
 * The tool sources under a reply, kept while the executed search and research calls stay the
 * same. Keyed on the whole parts list, every streamed chunk of the answer after a deep research
 * re-parsed the research envelope (tens of KB) on the main thread.
 */
@Composable
internal fun rememberToolCitationSources(parts: List<UIMessagePart>): List<ToolCitationSource> =
    remember(citationToolKey(parts)) { collectToolCitationSources(parts) }

internal fun collectToolCitationSources(parts: List<UIMessagePart>): List<ToolCitationSource> {
    toolSourceCollections++
    val out = LinkedHashMap<String, ToolCitationSource>()
    for (part in parts) {
        if (part !is UIMessagePart.Tool || !part.isExecuted) continue
        val container = when (part.toolName) {
            "search_web" -> "items"
            "deep_research", "research_digest" -> "sources"
            else -> continue
        }
        val json = parseToolOutputContent(part) as? JsonObject ?: continue
        val items = json[container] as? JsonArray ?: continue
        for (item in items) {
            val row = item as? JsonObject ?: continue
            val id = (row["id"] as? JsonPrimitive)?.content ?: continue
            val url = (row["url"] as? JsonPrimitive)?.content ?: continue
            if (id.isBlank() || url.isBlank()) continue
            val host = runCatching { java.net.URI(url).host }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.removePrefix("www.")
                ?: url
            val title = (row["title"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: host
            // "Sources (N)" counted every gathered id, including pages the
            // engine never read (a fetch failure, a timeout, a recency drop). Those have a
            // read_error and no snippet: they are search hits, not sources the report drew on.
            // The keys are the envelope's (deepResearchEnvelope); search results carry no
            // read_error, so search_web is exempt.
            if (part.toolName != "search_web") {
                // contentOrNull (not content) so an explicit JSON null reads as absent: a
                // JsonNull primitive's content is the string "null", which is not blank.
                val readError = (row["read_error"] as? JsonPrimitive)
                    ?.contentOrNull?.takeIf { it.isNotBlank() }
                val text = (row["snippet"] as? JsonPrimitive)?.contentOrNull
                if (readError != null && text.isNullOrBlank()) continue
            }
            out.putIfAbsent(
                id,
                ToolCitationSource(id = id, title = title, url = url, host = host),
            )
        }
    }
    return out.values.toList()
}

/**
 * Explicit, always-available route to tool sources. Inline citation chips keep native touch
 * expansion; this disclosure guarantees separated minimum-size targets for every source and
 * stays independent of the token-usage telemetry setting.
 */
@Composable
internal fun ToolCitationSourcesDisclosure(
    sources: List<ToolCitationSource>,
    onOpenSource: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (sources.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        MessageMetaChip(
            icon = HugeIcons.Link01,
            text = stringResource(R.string.chat_tool_sources_count, sources.size),
            onClick = { expanded = true },
            // The first sites' icons say where the answer came from before it is opened.
            leading = { FaviconRow(urls = sources.map { it.url }, size = 16.dp) },
        )
    }
    if (expanded) {
        AppBottomSheet(
            onDismissRequest = { expanded = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        ) {
            ToolCitationSourceList(
                sources = sources,
                onOpenSource = { id ->
                    expanded = false
                    onOpenSource(id)
                },
            )
        }
    }
}

/** Every source, scrollable: a research reply can carry 50 and the sheet showed only the first screen. */
@Composable
internal fun ToolCitationSourceList(
    sources: List<ToolCitationSource>,
    onOpenSource: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        items(sources, key = { it.id }) { source ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .clickable { onOpenSource(source.id) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Favicon(url = source.url, modifier = Modifier.size(20.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = source.title,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = source.host,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
