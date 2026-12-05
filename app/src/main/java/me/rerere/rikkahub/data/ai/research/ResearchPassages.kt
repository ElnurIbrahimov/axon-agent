package me.rerere.rikkahub.data.ai.research

/**
 * Research upgrade R1.2 - a page is read as passages, not as its first few thousand characters.
 *
 * Before this, every source reached the writer as its head (36k chars spread over up to 12
 * sources, ~3k each), so a fact further down a long article never reached the report. Pages are
 * now cut into ~1,200-char passages on paragraph boundaries, every passage of the run is ranked
 * against the question and each sub-question (BM25, fused by reciprocal rank), and the writer gets
 * each source's opening passage plus its best passages, in page order.
 */
internal data class ResearchPassage(val sourceId: String, val index: Int, val text: String) {
    val id: String get() = "$sourceId.$index"
}

internal const val PASSAGE_CHARS = 1_200

/** Readers append this when they cut a page; it is not page content. */
private const val SOURCE_TRUNCATED_NOTE = "[source truncated]"

private val PARAGRAPH_BREAK = Regex("\\n\\s*\\n")
private val SENTENCE_END = Regex("(?<=[.!?。！？])\\s+")

/** The line `WebExtractor` puts under a table's header row: "| --- | --- |". */
private val TABLE_SEPARATOR = Regex("""^\|(?:\s*-{3,}\s*\|)+$""")

/**
 * Cuts [text] into passages of about [target] chars. Paragraphs (blank-line separated, which is how
 * `WebExtractor` emits a page) are packed together; a paragraph longer than the target - or a
 * rendered page that lost its paragraph breaks - is split on sentence ends, and only a sentence
 * that is itself too long is hard-cut. A passage that starts inside a table repeats the table's
 * header row, so its rows still say what each column is.
 */
internal fun chunkPassages(sourceId: String, text: String, target: Int = PASSAGE_CHARS): List<ResearchPassage> {
    val blocks = text.replace(SOURCE_TRUNCATED_NOTE, "")
        .split(PARAGRAPH_BREAK)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .flatMap { block -> if (block.length <= target) listOf(block) else splitLongBlock(block, target) }
    val passages = mutableListOf<String>()
    val current = StringBuilder()
    var header: String? = null
    blocks.forEach { block ->
        val row = block.startsWith("|")
        val isHeader = row && block.lines().getOrNull(1)?.trim()?.let { TABLE_SEPARATOR.matches(it) } == true
        if (!row) header = null
        if (isHeader) header = block
        if (current.isNotEmpty() && current.length + block.length + 2 > target) {
            passages += current.toString()
            current.clear()
        }
        if (current.isEmpty() && row && !isHeader) header?.let { current.append(it) }
        if (current.isNotEmpty()) current.append("\n\n")
        current.append(block)
    }
    if (current.isNotEmpty()) passages += current.toString()
    return passages.mapIndexed { index, passage -> ResearchPassage(sourceId, index, passage) }
}

private fun splitLongBlock(block: String, target: Int): List<String> {
    val pieces = mutableListOf<String>()
    val current = StringBuilder()
    block.split(SENTENCE_END).forEach { sentence ->
        if (current.isNotEmpty() && current.length + sentence.length + 1 > target) {
            pieces += current.toString()
            current.clear()
        }
        if (sentence.length > target) {
            if (current.isNotEmpty()) {
                pieces += current.toString()
                current.clear()
            }
            pieces += sentence.chunked(target)
        } else {
            if (current.isNotEmpty()) current.append(' ')
            current.append(sentence)
        }
    }
    if (current.isNotEmpty()) pieces += current.toString()
    return pieces
}

/**
 * The part of each source the writer sees, within [budgetChars] for the whole run.
 *
 * Every passage of every read source is ranked against the question and each distinct
 * sub-question; the rankings are fused (RRF). Each source first gets its opening passage and its
 * single best passage (so no read source silently drops out), then the remaining budget goes to
 * the next-best passages overall, at most [maxPerSource] per source. A source's chosen passages are joined in page order
 * with an elision mark between non-adjacent ones. Sources with no readable text are left out of
 * the map; the caller keeps their snippet or read error as before.
 */
internal fun selectSourcePassages(
    question: String,
    sources: List<ResearchSource>,
    budgetChars: Int,
    maxPerSource: Int = 5,
): Map<String, String> {
    val passages = sources
        .filter { it.text != null && it.readError == null }
        .flatMap { chunkPassages(it.id, it.text!!) }
    if (passages.isEmpty()) return emptyMap()
    val index = Bm25Index(passages.map { it.text })
    val queries = (listOf(question) + sources.mapNotNull { it.forSubQuestion }).distinct()
    val fused = reciprocalRankFusion(queries.map { index.top(it, passages.size) })
    // Passages that match no query term still rank, after every matching one, in page order.
    val ranked = fused.toSet()
    val order = fused + passages.indices.filter { it !in ranked }

    val chosen = mutableMapOf<String, MutableList<ResearchPassage>>()
    var used = 0
    fun take(passage: ResearchPassage): Boolean {
        val list = chosen.getOrPut(passage.sourceId) { mutableListOf() }
        if (list.size >= maxPerSource || used + passage.text.length > budgetChars) return false
        list += passage
        used += passage.text.length
        return true
    }
    // Pass 1: each source's opening passage (articles and Wikipedia state their key facts up
    // front), then its best-ranked passage.
    passages.filter { it.index == 0 }.forEach { take(it) }
    order.map { passages[it] }.distinctBy { it.sourceId }.forEach { if (chosen[it.sourceId]?.contains(it) != true) take(it) }
    // Pass 2: the rest of the budget by overall rank.
    order.map { passages[it] }.forEach { passage ->
        val list = chosen[passage.sourceId]
        if (list == null || passage !in list) take(passage)
    }
    return chosen.filterValues { it.isNotEmpty() }.mapValues { (_, list) ->
        val sorted = list.sortedBy { it.index }
        buildString {
            sorted.forEachIndexed { i, passage ->
                if (i > 0) append(if (passage.index == sorted[i - 1].index + 1) "\n\n" else "\n\n[…]\n\n")
                append(passage.text)
            }
        }
    }
}

private const val SLICE_ELISION = "\n\n[…]\n\n"

/**
 * A page longer than [maxChars], cut to fit: its opening passage, then the passages that best match
 * [focus] (BM25), then the rest from the top, joined in page order with an elision mark between
 * non-adjacent ones. A read used to keep only the page's first [maxChars], so a table or an answer
 * in a long page's back half never reached the extractor. With no focus, or no passage matching
 * it, the head is kept as before.
 */
internal fun focusedSlice(text: String, focus: String?, maxChars: Int): String {
    if (text.length <= maxChars) return text
    val query = focus?.trim().orEmpty()
    if (query.isEmpty()) return text.take(maxChars)
    val passages = chunkPassages("p", text)
    if (passages.isEmpty()) return text.take(maxChars)
    val ranked = Bm25Index(passages.map { it.text }).top(query, passages.size)
    if (ranked.isEmpty()) return text.take(maxChars)
    val chosen = java.util.TreeSet<Int>()
    var used = 0
    for (i in (listOf(0) + ranked + passages.indices).distinct()) {
        val cost = passages[i].text.length + SLICE_ELISION.length
        if (used + cost > maxChars) continue
        chosen += i
        used += cost
    }
    if (chosen.isEmpty()) return text.take(maxChars)
    val sorted = chosen.toList()
    return buildString {
        sorted.forEachIndexed { k, i ->
            if (k > 0) append(if (i == sorted[k - 1] + 1) "\n\n" else SLICE_ELISION)
            append(passages[i].text)
        }
    }
}
