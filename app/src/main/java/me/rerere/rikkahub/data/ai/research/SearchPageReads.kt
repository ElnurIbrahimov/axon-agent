package me.rerere.rikkahub.data.ai.research

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Research upgrade R3.1 - the Search depth reads pages. An engine caption is a line or two the
 * engine picked; the answer usually sits further down the page. search_web reads the top
 * results in parallel (each read bounded) and adds the passages of each page that best match
 * the query, so a quick answer rests on page text instead of captions.
 */
internal const val SEARCH_READ_PAGES = 4
internal const val SEARCH_PASSAGES_PER_PAGE = 2
internal const val SEARCH_READ_TIMEOUT_MS = 8_000L

/**
 * What a page read is for when its source does not say (search_web's reads carry only an address):
 * the read cuts a long page to its opening and the parts that match this, not to its head.
 */
internal class ReadFocus(val query: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ReadFocus>
}

/** The best [perPage] passages of [text] for [query], in page order; the opening passage when none match. */
internal fun bestPagePassages(query: String, text: String, perPage: Int = SEARCH_PASSAGES_PER_PAGE): List<String> {
    val passages = chunkPassages("p", text)
    if (passages.isEmpty()) return emptyList()
    val ranked = Bm25Index(passages.map { it.text }).top(query, perPage)
    return ranked.ifEmpty { listOf(0) }.sorted().map { passages[it].text }
}

/**
 * Adds `passages` to the first [pages] items with a web link. A page that fails, returns no
 * text or outlasts [timeoutMs] keeps its caption only.
 */
internal suspend fun withPagePassages(
    query: String,
    items: List<JsonObject>,
    read: suspend (String) -> String?,
    pages: Int = SEARCH_READ_PAGES,
    timeoutMs: Long = SEARCH_READ_TIMEOUT_MS,
): List<JsonObject> = coroutineScope {
    val targets = items.withIndex()
        .mapNotNull { (index, item) ->
            val url = (item["url"] as? JsonPrimitive)?.contentOrNull
            if (url != null && (url.startsWith("https://") || url.startsWith("http://"))) index to url else null
        }
        .take(pages)
    val found = targets.map { (index, url) ->
        async(ReadFocus(query)) { index to readOrNull(url, read, timeoutMs)?.let { bestPagePassages(query, it) } }
    }.awaitAll().toMap()
    items.mapIndexed { index, item ->
        val passages = found[index].orEmpty()
        if (passages.isEmpty()) item else JsonObject(item + ("passages" to JsonArray(passages.map(::JsonPrimitive))))
    }
}

private suspend fun readOrNull(url: String, read: suspend (String) -> String?, timeoutMs: Long): String? =
    try {
        withTimeout(timeoutMs) { read(url) }?.takeIf { it.isNotBlank() }
    } catch (_: TimeoutCancellationException) {
        null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
