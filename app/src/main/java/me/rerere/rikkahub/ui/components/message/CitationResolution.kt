package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart

/**
 * One resolver for BOTH citation producers: `search_web` output carries
 * `items`, `deep_research` output carries `sources`, and both rows share the {id,url}
 * shape. The old inline resolver only knew search_web, so research citation chips could
 * never resolve against the tool that produced them.
 *
 * Returns the URL for [citationId], or null when nothing in the message produced it
 * (caller decides the UI: toast, not a silent no-op).
 *
 * Output is read through the provenance-aware projection: executed tool results carry an
 * app-generated untrusted-content header before the JSON envelope, which a raw parse cannot
 * read. IDs are opaque and may be longer than six characters (search ids include a per-call
 * prefix); never infer an id from its length.
 */
internal fun resolveCitationUrl(parts: List<UIMessagePart>, citationId: String): String? =
    resolveCitationSource(parts, citationId)?.url

/**
 * Research upgrade R3.4 - what a tapped citation shows: the page, its date, and the exact words
 * the claim rests on. [quotes] are the research facts' verified quotes, or for a search result
 * the page passages it was read with; [snippet] is the engine caption or page preview, shown only
 * when there is no quote.
 */
data class CitationSource(
    val title: String,
    val url: String,
    val domain: String,
    val published: String?,
    val quotes: List<String>,
    val snippet: String?,
)

internal fun resolveCitationSource(parts: List<UIMessagePart>, citationId: String): CitationSource? =
    citationSourcesOf(parts)[citationId]

/**
 * Every citable source the message's tools produced, by id, read in ONE pass over the tool
 * outputs. Resolving each marker on its own re-parsed every tool output per marker, which froze
 * a long brief with dozens of citations when it opened. The first producer of an id wins.
 */
internal fun citationSourcesOf(parts: List<UIMessagePart>): Map<String, CitationSource> {
    val sources = LinkedHashMap<String, CitationSource>()
    for (part in parts) {
        if (part !is UIMessagePart.Tool || !part.isExecuted) continue
        val container = when (part.toolName) {
            "search_web" -> "items"
            "deep_research" -> "sources"
            // The digest returns the same envelope; without this the
            // digest's citation chips could never resolve against their own tool.
            "research_digest" -> "sources"
            else -> continue
        }
        val json = parseToolOutputContent(part) as? JsonObject ?: continue
        val items = json[container] as? JsonArray ?: continue
        for (item in items) {
            val row = item as? JsonObject ?: continue
            val id = row.text("id") ?: continue
            if (id in sources) continue
            val url = row.text("url") ?: continue
            sources[id] = CitationSource(
                title = row.text("title").orEmpty(),
                url = url,
                domain = runCatching { java.net.URI(url).host }.getOrNull()?.removePrefix("www.")
                    ?: row.text("domain").orEmpty(),
                published = row.text("published") ?: row.text("publishedDate"),
                quotes = ((row["quotes"] ?: row["passages"]) as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotEmpty) },
                snippet = row.text("snippet") ?: row.text("text"),
            )
        }
    }
    return sources
}

/**
 * What [citationSourcesOf] depends on: the executed citation tools (an executed output never
 * changes), not the text streaming around them. Keyed on the whole parts list, every streamed
 * chunk re-parsed every search result's JSON.
 */
internal fun citationToolKey(parts: List<UIMessagePart>): List<String> =
    parts.mapNotNull { part ->
        (part as? UIMessagePart.Tool)
            ?.takeIf { it.isExecuted && it.toolName in CITATION_TOOLS }
            ?.toolCallId
    }

private val CITATION_TOOLS = setOf("search_web", "deep_research", "research_digest")

/** A saved research source as a tapped citation (Research history). */
internal fun me.rerere.rikkahub.data.ai.research.ResearchSource.toCitationSource(): CitationSource =
    CitationSource(
        title = title,
        url = url,
        domain = domain,
        published = publishedDate,
        quotes = quotes,
        snippet = text?.takeIf { readError == null },
    )

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

/**
 * A link that opens [url] scrolled to [quote] and highlights it (a URL text fragment, honoured
 * by Chrome and most Android browsers; others just open the page). A long quote is matched by
 * its first five and last three words.
 */
internal fun textFragmentUrl(url: String, quote: String): String {
    val words = quote.trim().trim('"', '“', '”').split(Regex("\\s+")).filter { it.isNotEmpty() }
    val directive = if (words.size <= 10) {
        fragmentEncode(words.joinToString(" "))
    } else {
        fragmentEncode(words.take(5).joinToString(" ")) + "," + fragmentEncode(words.takeLast(3).joinToString(" "))
    }
    return url.substringBefore('#') + "#:~:text=" + directive
}

private fun fragmentEncode(text: String): String =
    java.net.URLEncoder.encode(text, "UTF-8").replace("+", "%20").replace("-", "%2D")

/** Research round marker shape: [citation,domain](id) - see DeepResearchEngine. */
internal val CITATION_MARKER = Regex("""\[citation,([^\[\]]+)\]\(([^()\s]+)\)""")

/**
 * Model-authored citation markers are display-verified against
 * the tool results that actually produced the sources:
 *
 *  - the chip's domain is replaced with the resolved URL's host, so the model cannot label
 *    source A with domain B (the old chip rendered whatever domain text the model wrote);
 *  - an id that no tool result produced is rendered as plain "(unverified citation)" text
 *    instead of a dead chip that looks exactly like a real one.
 *
 * Only assistant text should pass through this; user text is left alone.
 */
internal fun normalizeCitationMarkers(text: String, parts: List<UIMessagePart>): String {
    if ("[citation," !in text) return text
    return normalizeCitationMarkers(text, citationSourcesOf(parts))
}

/** [normalizeCitationMarkers] against an already-built [citationSourcesOf] map. */
internal fun normalizeCitationMarkers(text: String, sources: Map<String, CitationSource>): String {
    if ("[citation," !in text) return text
    return CITATION_MARKER.replace(text) { match ->
        val id = match.groupValues[2]
        val url = sources[id]?.url
        if (url == null) {
            "(unverified citation)"
        } else {
            val host = runCatching { java.net.URI(url).host }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.removePrefix("www.")
                ?: "source"
            "[citation,$host]($id)"
        }
    }
}
