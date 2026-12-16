package me.rerere.rikkahub.ui.components.richtext

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEachIndexed
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.ReadingSpacing
import me.rerere.rikkahub.utils.stripMarkdown
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode

/*
 * HTML in a reply, drawn by MarkdownBlock itself (B6). A reply used to switch whole to a second
 * renderer (Markdown to HTML to Jsoup) when it held an HTML block or an inline tag outside a short
 * list: it lost find-in-chat, read-along, the reveal fade, the caret and settling, and Jsoup ate
 * words such as `<String>`. Now a few tags are drawn here with MarkdownBlock's own pieces:
 * <details>/<summary>, <table>, <progress>, <img> and <hr> as blocks; layout tags (<div>, <p>,
 * <center>...) as just what they hold; <br>, a styled <span> or <font> and the tags of
 * InlineHtmlTags.kt inside text. The text inside them is Markdown, and every other tag shows as the
 * text it is.
 */

/** A piece of an HTML block: Markdown text, a tag drawn here, or (across blocks) a block of the reply. */
internal sealed interface HtmlPart

/** Markdown source between the drawn tags; any other tag stays in it, as text. */
internal data class HtmlText(val text: String) : HtmlPart

/**
 * A tag drawn here and what is inside it; [open] is the tag as written. [closed] is false while its
 * end tag has not come (a reply still being written, or one that never wrote it).
 */
internal data class HtmlElement(
    val name: String,
    val attrs: Map<String, String>,
    val children: List<HtmlPart>,
    val open: String,
    val closed: Boolean = true,
) : HtmlPart

/** Block [index] of the reply, inside a <details> that runs over several blocks; it is drawn as usual. */
internal data class HtmlBlockRef(val index: Int) : HtmlPart

/** Layout tags, drawn as just what they hold (centred when they ask to be). */
private val TRANSPARENT_TAGS = setOf("div", "p", "center", "section", "article", "header", "footer", "main", "figure", "figcaption")

/** Tags drawn as the Markdown they stand for: a heading, a list, a code block, a quote. */
private val MARKDOWN_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "pre", "blockquote")

/** Tags that hold content, and tags that stand alone (their end tag, if written, is left out). */
private val CONTAINER_TAGS = setOf("details", "summary", "table", "caption", "thead", "tbody", "tfoot", "tr", "th", "td") +
    TRANSPARENT_TAGS + MARKDOWN_TAGS
private val VOID_TAGS = setOf("img", "hr", "progress")

/** The tags drawn as blocks of their own. */
internal val HTML_BLOCK_TAGS: Set<String> = CONTAINER_TAGS + VOID_TAGS

/**
 * Outer tags that, opened at the start of a finished block with prose after them and never closed,
 * were a mention ("<table> is slow on phones."). Not a row, a cell, a summary or a list item (parts
 * of a structure), nor <p>, whose end tag HTML lets a writer leave out.
 */
private val MENTION_TAGS = setOf("details", "table", "ul", "ol", "pre", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6") +
    (TRANSPARENT_TAGS - "p")

/** The inline tags drawn as styles or links (InlineHtmlTags.kt), and <br>. */
private val INLINE_TAG_NAMES = setOf(
    "sup", "sub", "u", "ins", "mark", "kbd", "small", "b", "strong", "i", "em", "s", "del", "strike", "code",
    "span", "font", "a", "br",
)

/** True when the renderer draws a tag of this (lower-case) name, as a block or inside text. */
internal fun isKnownHtmlTagName(name: String): Boolean = name in HTML_BLOCK_TAGS || name in INLINE_TAG_NAMES

/**
 * A comment, or a start or end tag: 1 is "/" on an end tag, 2 the name, 3 the attributes. The
 * attribute count is capped: a giant tag could otherwise run Android's regex engine out of stack
 * (it stays text).
 */
private val HTML_TOKEN = Regex(
    """<!--[\s\S]*?(?:-->|$)|<(/?)([A-Za-z][A-Za-z0-9-]*)((?:\s+[A-Za-z:_][A-Za-z0-9_.:-]*(?:\s*=\s*(?:[^\s"'=<>`]+|'[^']*'|"[^"]*"))?){0,64})\s*/?>"""
)

private val HTML_ATTRIBUTE = Regex("""([A-Za-z:_][A-Za-z0-9_.:-]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""")

/**
 * Where the whole start tag, end tag or comment that begins at [at] of [text] ends (exclusive); -1
 * when none begins there, or it has no `>` (a comment no `-->`) yet.
 */
internal fun htmlTokenEndAt(text: CharSequence, at: Int): Int {
    val m = HTML_TOKEN.toPattern().matcher(text).region(at, text.length)
    if (!m.lookingAt()) return -1
    if (m.group(2) == null && !text.substring(m.start(), m.end()).endsWith("-->")) return -1
    return m.end()
}

/**
 * The code spans of [text] (`` `<details>` ``), as the Markdown inside an HTML block reads them, in
 * one pass from the left where whichever starts first wins (as CommonMark reads them):
 * - a run of backticks looks ahead for the next run of the same length, passing over whole tags
 *   only (a backtick in an attribute value is not one); found, the whole span is code, tags in it
 *   included (`` `</details>` ``, `` `<code>` ``);
 * - a <code>, <pre>, <kbd> or <samp> start tag outside a span skips its body, which is code (or a
 *   key) already: a lone backtick in `<code>`</code>` pairs with nothing.
 * Sorted, none overlapping. A run that finds no partner is a literal backtick.
 */
internal fun codeSpanRanges(text: CharSequence): List<IntRange> {
    if (text.indexOf('`') < 0) return emptyList()
    val out = ArrayList<IntRange>()
    // Run lengths already looked for to the end with no partner: a later run of one finds none either.
    val noPartner = HashSet<Int>()
    var i = 0
    while (i < text.length) {
        if (text[i] == '<') {
            i = afterTagOrCodeBody(text, i)
            continue
        }
        if (text[i] != '`') {
            i++
            continue
        }
        var j = i
        while (j < text.length && text[j] == '`') j++
        val length = j - i
        val close = if (length in noPartner) -1 else closingRun(text, j, length)
        if (close < 0) {
            noPartner += length
            i = j
            continue
        }
        out += i until close + length
        i = close + length
    }
    return out
}

/** Where the next run of exactly [length] backticks from [from] starts, passing over whole tags; -1 when none comes. */
private fun closingRun(text: CharSequence, from: Int, length: Int): Int {
    var k = from
    while (k < text.length) {
        when (text[k]) {
            '<' -> {
                val end = htmlTokenEndAt(text, k)
                k = if (end > k) end else k + 1
            }
            '`' -> {
                var m = k
                while (m < text.length && text[m] == '`') m++
                if (m - k == length) return k
                k = m
            }
            else -> k++
        }
    }
    return -1
}

/** The end tags of the elements whose body is code (or a key) already, for [codeSpanRanges]. */
private val CODE_BODY_END: Map<String, Regex> = listOf("pre", "code", "kbd", "samp").associateWith { name ->
    Regex("</" + name + "\\s*>", RegexOption.IGNORE_CASE)
}

/**
 * Where to go on from a `<` at [at] of [text]: after the whole tag there, or, for a <pre>, <code>,
 * <kbd> or <samp> start tag whose end tag comes later, after that end tag; else past the `<` alone.
 */
private fun afterTagOrCodeBody(text: CharSequence, at: Int): Int {
    val end = htmlTokenEndAt(text, at)
    if (end <= at) return at + 1
    val tag = htmlTagParts(text.subSequence(at, end).toString())
    val bodyEnd = tag?.takeIf { !it.closing }?.let { CODE_BODY_END[it.name] } ?: return end
    val close = bodyEnd.find(text, end) ?: return end
    return close.range.last + 1
}

/** The tokens of [html] outside its code spans, in order ([codeSpanRanges]). */
private fun htmlTokensOutsideCode(html: String): Sequence<MatchResult> {
    val code = codeSpanRanges(html)
    if (code.isEmpty()) return HTML_TOKEN.findAll(html)
    var c = 0
    return HTML_TOKEN.findAll(html).filter { m ->
        while (c < code.size && code[c].last < m.range.first) c++
        !(c < code.size && m.range.first in code[c])
    }
}

/** The attributes written in a tag's attribute text, by lower-case name. */
internal fun htmlAttributes(attrs: String): Map<String, String> {
    if (attrs.isBlank()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    HTML_ATTRIBUTE.findAll(attrs).forEach { m ->
        val value = m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value ?: ""
        out.putIfAbsent(m.groupValues[1].lowercase(), decodeBasicEntities(value))
    }
    return out
}

/** A character reference: a few names, or a decimal or hex number. */
private val CHARACTER_REFERENCE = Regex("&(#[0-9]{1,7}|#[xX][0-9A-Fa-f]{1,6}|quot|apos|amp|lt|gt|nbsp);")

private val NAMED_CHARACTERS = mapOf("quot" to "\"", "apos" to "'", "amp" to "&", "lt" to "<", "gt" to ">", "nbsp" to "\u00A0")

/** [text] with its character references read (`&amp;`, `&#38;`, `&#x26;` are all `&`); an unknown one stays as written. */
private fun decodeBasicEntities(text: String): String {
    if ('&' !in text) return text
    return CHARACTER_REFERENCE.replace(text) { m ->
        val name = m.groupValues[1]
        val codePoint = when {
            name.startsWith("#x") || name.startsWith("#X") -> name.substring(2).toIntOrNull(16)
            name.startsWith("#") -> name.substring(1).toIntOrNull()
            else -> null
        }
        when {
            codePoint != null -> if (codePoint in 1..0x10FFFF && codePoint !in 0xD800..0xDFFF) String(Character.toChars(codePoint)) else m.value
            else -> NAMED_CHARACTERS[name] ?: m.value
        }
    }
}

/** One start or end tag: whether it ends an element, its lower-case name, and its attribute text. */
internal class HtmlTagParts(val closing: Boolean, val name: String, val attrs: String)

/** [tag] read as one start or end tag; null for a comment or what is not a tag. */
internal fun htmlTagParts(tag: String): HtmlTagParts? {
    val m = HTML_TOKEN.matchEntire(tag.trim()) ?: return null
    val name = m.groups[2]?.value ?: return null
    return HtmlTagParts(closing = m.groupValues[1] == "/", name = name.lowercase(), attrs = m.groupValues[3])
}

/** The lower-case name of [tag] when it is one start or end tag, else null (a comment, or not a tag). */
internal fun htmlTagName(tag: String): String? = htmlTagParts(tag)?.name

/**
 * True when an HTML tag inside a paragraph always shows as the text it is (`List<String>`,
 * `a<b and c>d`, `<aside>`). Comments, <br> and the inline tags drawn as styles never do; a tag drawn
 * here ([isDrawnHtmlTag]) does unless it is structure ([structuralHtmlTags]).
 */
internal fun htmlTagShowsAsText(tag: String): Boolean {
    val t = tag.trim()
    if (t.startsWith("<!--")) return false
    if (inlineHtmlTag(t) != null) return false
    val name = htmlTagName(t) ?: return true
    return name != "br" && name !in HTML_BLOCK_TAGS
}

/** True when [tag] is one of the tags drawn here (<details>, <table>, <div>, <img>...). */
internal fun isDrawnHtmlTag(tag: String): Boolean {
    val name = htmlTagName(tag) ?: return false
    return name in HTML_BLOCK_TAGS
}

/**
 * [tag] when it is an <img> with a source or a <progress> with a value, drawn where it is written in
 * a paragraph; null otherwise (a bare `<img>` or `<progress>` in prose is a mention, shown as text).
 */
internal fun inlineHtmlWidget(tag: String): HtmlTagParts? {
    val parts = htmlTagParts(tag) ?: return null
    if (parts.closing) return null
    val needs = when (parts.name) {
        "img" -> "src"
        "progress" -> "value"
        else -> return null
    }
    return parts.takeIf { !htmlAttributes(it.attrs)[needs].isNullOrBlank() }
}

/** True when prose follows a start tag on its line ("<div> is a block element"): a mention, not structure. */
private fun followedByProse(html: String, from: Int): Boolean {
    var i = from
    while (i < html.length && (html[i] == ' ' || html[i] == '\t')) i++
    return i < html.length && html[i] != '\n' && html[i] != '\r' && html[i] != '<'
}

/**
 * The drawn tags (<details>, <div>...) that HTML blocks above a block left open, by name and count.
 * A closing tag in a paragraph that ends one of them is structure, not text.
 */
@Immutable
internal data class OpenHtml(val counts: Map<String, Int>) {
    companion object {
        val NONE = OpenHtml(emptyMap())
    }
}

private fun MutableMap<String, Int>.release(name: String) {
    val left = (this[name] ?: 0) - 1
    if (left > 0) this[name] = left else remove(name)
}

/**
 * Counts the elements [html] (an HTML block) opens and closes into [open]. In a finished block a
 * start tag with prose after it on its line is a mention and opens nothing.
 */
private fun countOpenHtml(html: String, open: MutableMap<String, Int>, finished: Boolean) {
    // Read as HtmlTreeBuilder reads it: a tag in a code span, or in a <pre>'s text, is code.
    var skipTo = 0
    for (m in htmlTokensOutsideCode(html)) {
        if (m.range.first < skipTo) continue
        val name = m.groups[2]?.value?.lowercase() ?: continue
        if (name !in CONTAINER_TAGS) continue
        when {
            m.groupValues[1] == "/" -> open.release(name)
            finished && followedByProse(html, m.range.last + 1) -> Unit
            else -> open[name] = (open[name] ?: 0) + 1
        }
        if (name == "pre" && m.groupValues[1] != "/") skipTo = PRE_END.find(html, m.range.last + 1)?.range?.first ?: html.length
    }
}

/**
 * The start offsets of the drawn tags inside [node] (a paragraph or a block; code is skipped) that are
 * structure, not text: one side of an open/close pair written there, or a closing tag that ends an
 * element [open] before it (it uses that up). A lone mention ("wrap it in a <div>", "a <table> is
 * slow") is neither: it stays text, because dropping words from prose is what MD1 fixed. An HTML
 * block inside a list or quote counts into [open].
 */
internal fun structuralHtmlTags(node: ASTNode, content: String, open: MutableMap<String, Int>): Set<Int> {
    val tags = ArrayList<Pair<Int, HtmlTagParts>>()
    collectDrawnTags(node, content, tags, open)
    if (tags.isEmpty()) return emptySet()
    val waiting = HashMap<String, ArrayList<Int>>()
    val structural = HashSet<Int>()
    for ((at, tag) in tags) {
        if (!tag.closing) {
            waiting.getOrPut(tag.name) { ArrayList() } += at
            continue
        }
        val opens = waiting[tag.name]
        if (!opens.isNullOrEmpty()) {
            structural += opens.removeAt(opens.lastIndex)
            structural += at
        } else if ((open[tag.name] ?: 0) > 0) {
            open.release(tag.name)
            structural += at
        }
    }
    return structural
}

private fun collectDrawnTags(node: ASTNode, content: String, out: MutableList<Pair<Int, HtmlTagParts>>, open: MutableMap<String, Int>) {
    when (node.type) {
        MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK -> Unit
        MarkdownTokenTypes.HTML_TAG ->
            htmlTagParts(content.substring(node.startOffset, node.endOffset))
                ?.takeIf { it.name in HTML_BLOCK_TAGS }
                ?.let { out += node.startOffset to it }
        MarkdownElementTypes.HTML_BLOCK -> countOpenHtml(content.substring(node.startOffset, node.endOffset), open, finished = true)
        else -> node.children.forEach { collectDrawnTags(it, content, out, open) }
    }
}

/**
 * For each block of a reply, the drawn tags left open before it ([OpenHtml]); empty when none ever
 * are. [streaming]: the reply is being written, so its last block may still close its tags.
 */
internal fun htmlOpenBefore(blocks: List<ShownBlock>, streaming: Boolean = false, memo: HtmlScanMemo? = null): List<OpenHtml> {
    if (blocks.none { it.hasHtmlLead() }) {
        memo?.keepOpen(emptyList(), emptyList(), emptyMap())
        return emptyList()
    }
    val finished = finishedCount(blocks)
    val out = ArrayList<OpenHtml>(blocks.size)
    var open = HashMap<String, Int>()
    var from = 0
    if (memo != null) {
        // The finished blocks read on an earlier parse are read the same way again: start after them.
        from = minOf(samePrefix(memo.openBlocks, blocks), memo.openBefore.size)
        out.addAll(memo.openBefore.subList(0, from))
        open = HashMap(if (from < memo.openBefore.size) memo.openBefore[from].counts else memo.openAfter)
    }
    var openAfterFinished: Map<String, Int> = if (from == finished) HashMap(open) else emptyMap()
    for (k in from until blocks.size) {
        val block = blocks[k]
        out += if (open.isEmpty()) OpenHtml.NONE else OpenHtml(HashMap(open))
        val html = block.htmlSource()
        if (html != null) {
            countOpenHtml(html, open, finished = !(streaming && block.live))
        } else if (open.isNotEmpty()) {
            block.nodes.forEach { structuralHtmlTags(it, block.content, open) }
        }
        if (k == finished - 1) openAfterFinished = HashMap(open)
    }
    memo?.keepOpen(blocks.subList(0, finished).toList(), out.subList(0, finished).toList(), openAfterFinished)
    return if (out.any { it.counts.isNotEmpty() }) out else emptyList()
}

/**
 * What [htmlRunsOf] and [htmlOpenBefore] found in a streaming reply's finished blocks, kept from one
 * parse to the next: a finished block never changes, so they are not read again on every tick
 * (they used to be, the whole reply each time, and every <details> rebuilt). Mutated only by the
 * reply's own parse flow, one parse at a time.
 */
internal class HtmlScanMemo {
    var openBlocks: List<ShownBlock> = emptyList()
        private set
    var openBefore: List<OpenHtml> = emptyList()
        private set
    var openAfter: Map<String, Int> = emptyMap()
        private set
    var runBlocks: List<ShownBlock> = emptyList()
        private set

    /** The runs that ended inside [runBlocks]; the scan for runs goes on from [runsFrom]. */
    var runs: List<HtmlRun> = emptyList()
        private set
    var runsFrom: Int = 0
        private set

    /** The run still open at [runsFrom] (a <details> being written, a table not closed yet), read up to its last finished block. */
    var pending: PendingRun? = null
        private set

    /** How many blocks the run scan has read with this memo (tests check a tick reads only the tail). */
    var blocksRead = 0

    fun keepOpen(blocks: List<ShownBlock>, before: List<OpenHtml>, after: Map<String, Int>) {
        openBlocks = blocks
        openBefore = before
        openAfter = after
    }

    fun keepRuns(blocks: List<ShownBlock>, runs: List<HtmlRun>, from: Int, pending: PendingRun?) {
        runBlocks = blocks
        this.runs = runs
        runsFrom = from
        this.pending = pending
    }
}

/**
 * An open run starting at block [start] for [tag], read up to its finished block [scannedTo]: [depth]
 * of [tag] open after it, and (for a <details>) the builder's state after it, to go on from.
 */
internal class PendingRun(val start: Int, val tag: String, val scannedTo: Int, val depth: Int, val builder: HtmlTreeBuilder?)

/** How many of [blocks] are finished: all but a last one still being written. */
private fun finishedCount(blocks: List<ShownBlock>): Int = if (blocks.lastOrNull()?.live == true) blocks.size - 1 else blocks.size

/** How many leading blocks of [blocks] are the same as [kept]. */
private fun samePrefix(kept: List<ShownBlock>, blocks: List<ShownBlock>): Int {
    val n = minOf(kept.size, blocks.size)
    var k = 0
    while (k < n && kept[k] == blocks[k]) k++
    return k
}

/** Builds the pieces of an HTML block from its tags and text, closing what HTML lets a writer leave open. */
internal class HtmlTreeBuilder {
    /** [midLine]: written after words on its line ("Use a <div> here"), not first on it. */
    private class Open(val name: String, val attrs: Map<String, String>, val open: String, val prose: Boolean, val order: Int, val midLine: Boolean) {
        val children = ArrayList<HtmlPart>()
    }

    private val root = ArrayList<HtmlPart>()
    private val stack = ArrayList<Open>()
    private val pending = StringBuilder()

    /** The fewest elements open since [startBlock]: what is above it was opened in this block. */
    private var lowWater = 0

    /** Start tags in the order written (elements and the ones kept as text past MAX_HTML_DEPTH). */
    private var order = 0

    /** The start tags kept as text past MAX_HTML_DEPTH and not ended yet, by name: their order. */
    private val overflow = HashMap<String, ArrayList<Int>>()

    private fun current(): MutableList<HtmlPart> = stack.lastOrNull()?.children ?: root

    /** A copy to go on from: the pieces and the open elements so far (pieces never change once made). */
    fun copy(): HtmlTreeBuilder {
        val c = HtmlTreeBuilder()
        c.root.addAll(root)
        for (o in stack) c.stack += Open(o.name, o.attrs, o.open, o.prose, o.order, o.midLine).also { it.children.addAll(o.children) }
        c.pending.append(pending)
        c.lowWater = lowWater
        c.order = order
        for ((name, kept) in overflow) c.overflow[name] = ArrayList(kept)
        return c
    }

    private fun flushText() {
        if (pending.isEmpty()) return
        current() += HtmlText(pending.toString())
        pending.setLength(0)
    }

    fun text(chunk: CharSequence) {
        pending.append(chunk)
    }

    fun ref(index: Int) {
        flushText()
        current() += HtmlBlockRef(index)
    }

    fun startBlock() {
        lowWater = stack.size
    }

    /** How many elements of each name are open. */
    fun openCounts(): MutableMap<String, Int> = stack.groupingBy { it.name }.eachCount().toMutableMap()

    fun feed(html: String) {
        // The text between the tags is Markdown: a tag inside its code span (`` `</details>` ``) is
        // code, as it is in a paragraph, not structure.
        val code = codeSpanRanges(html)
        var c = 0
        var at = 0
        while (true) {
            val m = HTML_TOKEN.find(html, at) ?: break
            while (c < code.size && code[c].last < m.range.first) c++
            if (c < code.size && m.range.first in code[c]) {
                text(html.subSequence(at, code[c].last + 1))
                at = code[c].last + 1
                continue
            }
            if (m.range.first > at) text(html.subSequence(at, m.range.first))
            at = m.range.last + 1
            val name = m.groups[2]?.value?.lowercase()
            when {
                name == null -> Unit // a comment: not drawn
                name !in HTML_BLOCK_TAGS -> text(m.value)
                m.groupValues[1] == "/" -> endTag(name, m.value)
                // A <pre> holds its text as written: tags in it are code, not structure.
                name == "pre" -> at = rawElement(html, at, m)
                else -> open(name, htmlAttributes(m.groupValues[3]), m.value, followedByProse(html, at))
            }
        }
        if (at < html.length) text(html.subSequence(at, html.length))
    }

    /**
     * An end tag: it ends a start tag kept as text past MAX_HTML_DEPTH when that one came after the
     * open element of its name (it stays text too, so the pair reads as written and no element
     * outside is closed early), else it closes its element.
     */
    private fun endTag(name: String, raw: String) {
        val kept = overflow[name]
        val at = stack.indexOfLast { it.name == name }
        if (kept != null && kept.isNotEmpty() && (at < 0 || kept[kept.lastIndex] > stack[at].order)) {
            kept.removeAt(kept.lastIndex)
            text(raw)
            return
        }
        close(name)
    }

    /** A <pre> and its text up to its end tag (or the end, while it is being written); returns where to go on. */
    private fun rawElement(html: String, from: Int, start: MatchResult): Int {
        if (!open("pre", htmlAttributes(start.groupValues[3]), start.value, followedByProse(html, from))) return from
        val end = PRE_END.find(html, from)
        val stop = end?.range?.first ?: html.length
        text(html.subSequence(from, stop))
        if (end == null) return html.length
        close("pre")
        return end.range.last + 1
    }

    /**
     * Opens [name]; false (and the tag stays text) when MAX_HTML_DEPTH elements are open already, or
     * for an <img> with no source, which would draw nothing.
     */
    private fun open(name: String, attrs: Map<String, String>, raw: String, prose: Boolean): Boolean {
        if (name in VOID_TAGS && !voidDraws(name, attrs)) {
            text(raw)
            return false
        }
        if (name !in VOID_TAGS && stack.size >= MAX_HTML_DEPTH) {
            text(raw)
            overflow.getOrPut(name) { ArrayList() } += order++
            return false
        }
        // Words before it on its line (in the text not yet placed): a mention mid-sentence.
        val lineStart = pending.lastIndexOf("\n") + 1
        val midLine = (lineStart until pending.length).any { !pending[it].isWhitespace() }
        flushText()
        // A new row, cell or list item ends the one still open (HTML lets their end tags out).
        when (name) {
            "tr" -> closeOpen(setOf("tr"), stopAt = setOf("table", "thead", "tbody", "tfoot"))
            "td", "th" -> closeOpen(setOf("td", "th"), stopAt = setOf("tr", "table"))
            "thead", "tbody", "tfoot" -> closeOpen(setOf("thead", "tbody", "tfoot"), stopAt = setOf("table"))
            "li" -> closeOpen(setOf("li"), stopAt = setOf("ul", "ol"))
        }
        if (name in VOID_TAGS) current() += HtmlElement(name, attrs, emptyList(), raw) else stack += Open(name, attrs, raw, prose, order++, midLine)
        return true
    }

    /** An end tag closes its element and what is still open inside it; one with nothing to close is left out. */
    fun close(name: String) {
        val at = stack.indexOfLast { it.name == name }
        if (at < 0) return
        flushText()
        popTo(at, written = true)
    }

    private fun closeOpen(names: Set<String>, stopAt: Set<String>) {
        for (i in stack.indices.reversed()) {
            val name = stack[i].name
            if (name in names) {
                popTo(i, written = false)
                return
            }
            if (name in stopAt) return
        }
    }

    /**
     * Ends the elements from [index] up: the one at [index] by its end tag when [written], the ones
     * inside it by the end of their parent. A start tag kept as text inside them can no longer be
     * ended.
     */
    private fun popTo(index: Int, written: Boolean) {
        val outer = stack[index].order
        while (stack.size > index) pop(ended = written && stack.size == index + 1)
        overflow.values.forEach { kept -> kept.removeAll { it > outer } }
    }

    /**
     * Ends the innermost element. One ended only by its parent's end, written mid-sentence with
     * prose after it on its line, was a mention ("<td>Use a <div> here</td>"), as [settleMentions]
     * reads one at the end of a block: it goes back to text, and is never written back with an end
     * tag the writer did not write ([toHtmlSource]). One first on its line with its end tag left out
     * (`<td><div>Cell A</td>`) is structure, drawn as a browser draws it.
     */
    private fun pop(ended: Boolean) {
        val top = stack.removeAt(stack.lastIndex)
        lowWater = minOf(lowWater, stack.size)
        if (!ended && top.prose && top.midLine && top.name in MENTION_TAGS) {
            backToText(top)
            return
        }
        current() += HtmlElement(top.name, top.attrs, top.children.toList(), top.open, closed = true)
    }

    /** [top] (taken off the stack) as the text it was written as, joined to the text around it; what it held stays. */
    private fun backToText(top: Open) {
        val into = current()
        for (piece in listOf<HtmlPart>(HtmlText(top.open)) + top.children) {
            val last = into.lastOrNull()
            if (piece is HtmlText && last is HtmlText) into[into.lastIndex] = HtmlText(last.text + piece.text) else into += piece
        }
    }

    /**
     * At the end of a [finished] block: the outer tags it opened and never closed with prose after
     * them on their line ("<table> is slow on phones.") were mentions. They go back to being text,
     * joined to the text around them, and what they held stays where it was.
     */
    fun settleMentions(finished: Boolean) {
        if (!finished) return
        flushText()
        while (stack.size > lowWater) {
            val top = stack.last()
            if (!top.prose || top.name !in MENTION_TAGS) return
            stack.removeAt(stack.lastIndex)
            backToText(top)
        }
    }

    /** The pieces; an element still open (a reply being written) ends where the text does. */
    fun build(finished: Boolean = false): List<HtmlPart> {
        settleMentions(finished)
        flushText()
        while (stack.isNotEmpty()) {
            val top = stack.removeAt(stack.lastIndex)
            current() += HtmlElement(top.name, top.attrs, top.children.toList(), top.open, closed = false)
        }
        return root.toList()
    }
}

/**
 * True when a void tag draws something: an <img> with a source, an <hr>, and a <progress> (one with
 * no value is an empty bar, and its end tag goes with it).
 */
private fun voidDraws(name: String, attrs: Map<String, String>): Boolean = when (name) {
    "img" -> !attrs["src"].isNullOrBlank()
    else -> true
}

/** More open elements than this and a tag stays text: nothing is lost, and drawing stays shallow. */
private const val MAX_HTML_DEPTH = 32

private val PRE_END = Regex("</pre\\s*>", RegexOption.IGNORE_CASE)

/** The pieces of one HTML block's source ([finished]: the block is no longer being written). */
internal fun htmlParts(html: String, finished: Boolean = false): List<HtmlPart> =
    HtmlTreeBuilder().apply { feed(html) }.build(finished)

/** The inline tags drawn as styles only when written bare (`<b and c>` is text). */
private val BARE_STYLE_TAGS = INLINE_TAG_NAMES - setOf("span", "font", "a", "br")

/**
 * [text] with the HTML that MarkdownBlock does not show as text taken out, so read-along and
 * find-in-chat compare against the words on screen: comments go, <br> is a new line, the inline tags
 * drawn as styles or links go, and the tags drawn as structure go (a block tag written with its
 * partner somewhere in the text, an image with its source; a block tag leaves a line break). A tag
 * only mentioned ("List<String>", "wrap it in a <div>", "a <span>") stays, as it does on screen.
 */
internal fun htmlAsDrawn(
    text: String,
    streaming: Boolean = false,
    cache: Boolean = false,
    /** The Markdown parse it reads the structure from (a test hands it one that fails). */
    parse: (String) -> ASTNode = ::parseMarkdownTree,
): String {
    if ('<' !in text) return text
    val tokens = drawnTokens(text, streaming)
    if (tokens.isEmpty()) return text
    if (cache && !streaming) AsDrawnCache.get(text)?.let { return it }
    // A parse that fails leaves the text as it is: read-aloud, find and copy never see the failure.
    val structure = drawnAsStructure(text, tokens, parse) ?: return text
    val out = StringBuilder(text.length)
    var at = 0
    var t = 0
    while (t < tokens.size) {
        val m = tokens[t]
        out.append(text, at, m.range.first)
        at = m.range.last + 1
        val name = m.groups[2]?.value?.lowercase()
        val closing = m.groupValues[1] == "/"
        if (name == "pre" && structure[t] && !closing) {
            // A <pre> is drawn as its code (lowerToMarkdown): the tags in it as written, its
            // character references read (`&lt;` is `<` on screen, and is read aloud as one).
            var e = t + 1
            while (e < tokens.size && !(tokens[e].groupValues[1] == "/" && tokens[e].groupValues[2].equals("pre", ignoreCase = true))) e++
            // One with no end tag (still being written) is code to the end, as it is drawn.
            val stop = tokens.getOrNull(e)?.range?.first ?: text.length
            out.append('\n').append(preCode(text.substring(at, stop)).second).append('\n')
            at = tokens.getOrNull(e)?.range?.last?.plus(1) ?: text.length
            t = if (e < tokens.size) e + 1 else tokens.size
            continue
        }
        out.append(
            when {
                name == null -> ""
                name == "br" -> "\n"
                name in BARE_STYLE_TAGS -> if (m.groupValues[3].isBlank()) "" else m.value
                name == "span" || name == "font" || name == "a" -> if (structure[t]) "" else m.value
                name == "hr" -> "\n"
                // An <img> with no source is text wherever it is written.
                name == "img" -> if (inlineHtmlWidget(m.value) != null || (closing && structure[t])) "" else m.value
                name == "progress" -> if (inlineHtmlWidget(m.value) != null || structure[t]) "" else m.value
                name in HTML_BLOCK_TAGS -> if (structure[t]) "\n" else m.value
                else -> m.value
            },
        )
        t++
    }
    out.append(text, at, text.length)
    return out.toString().also { result -> if (cache && !streaming) AsDrawnCache.put(text, result) }
}

/**
 * The finished messages' text as drawn, for find (it reads every message again on each refresh): at
 * most [MAX_ENTRIES] texts and [MAX_CHARS] characters of them. A message still being written is
 * not kept (its caller does not ask): each refresh would add an entry and push the others out.
 */
internal object AsDrawnCache {
    const val MAX_ENTRIES = 64
    const val MAX_CHARS = 256_000
    private val map = LinkedHashMap<String, String>(16, 0.75f, true)
    private var chars = 0

    /** How many texts, and how many characters (texts and results), are kept (tests check the bounds). */
    val size: Int
        @Synchronized get() = map.size
    val keptChars: Int
        @Synchronized get() = chars

    @Synchronized
    fun clear() {
        map.clear()
        chars = 0
    }

    @Synchronized
    fun get(text: String): String? = map[text]

    @Synchronized
    fun put(text: String, drawn: String) {
        // One entry over the budget is not kept at all: it would hold up to twice the budget.
        if (text.length + drawn.length > MAX_CHARS) return
        map.put(text, drawn)?.let { chars -= it.length + text.length }
        chars += text.length + drawn.length
        val eldest = map.entries.iterator()
        while ((chars > MAX_CHARS || map.size > MAX_ENTRIES) && eldest.hasNext()) {
            val entry = eldest.next()
            if (entry.key == text) continue
            chars -= entry.key.length + entry.value.length
            eldest.remove()
        }
    }
}

/**
 * [text] with the tags the renderer draws taken out in one linear pass (no Markdown parse): what a
 * search of a <details>' hidden part reads while drawing. Comments go, <br> is a new line.
 */
internal fun htmlTagsDropped(text: String): String {
    if ('<' !in text) return text
    return HTML_TOKEN.replace(text) { m ->
        val name = m.groups[2]?.value?.lowercase()
        when {
            name == null -> ""
            name == "br" -> "\n"
            isKnownHtmlTagName(name) -> ""
            else -> m.value
        }
    }
}

/**
 * For each of [tokens], true when MarkdownBlock draws it as structure, not text: read from the
 * Markdown parse of [text] with the renderer's own rules (it used to pair tags by name over the
 * raw text, which missed an HTML block in a list item or a quote, and took a "<pre>" in prose for
 * code). A tag drawn as a block, in an HTML block (in a quote or a list too), is structure unless it
 * is a start tag with prose after it on its line that its block never closes (a mention). In prose,
 * the paragraph's structural tags ([structuralHtmlTags]: a pair, or the end of what HTML above left
 * open). A <span>, <font> or <a> is one when it pairs among its siblings ([matchingCloses]).
 */
private fun drawnAsStructure(text: String, tokens: List<MatchResult>, parse: (String) -> ASTNode): BooleanArray? {
    val blocks = ArrayList<IntRange>()
    val structural = HashSet<Int>()
    val pairedInline = HashSet<Int>()
    val open = HashMap<String, Int>()
    fun pairInline(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK,
            MarkdownElementTypes.HTML_BLOCK -> return
        }
        val children = node.children
        if (children.any { it.type == MarkdownTokenTypes.HTML_TAG }) {
            val tags = arrayOfNulls<InlineHtmlTag>(children.size)
            for (k in children.indices) {
                if (children[k].type == MarkdownTokenTypes.HTML_TAG) tags[k] = inlineHtmlTag(text.substring(children[k].startOffset, children[k].endOffset))
            }
            val closes = matchingCloses(tags)
            for (k in closes.indices) {
                if (closes[k] < 0) continue
                pairedInline += children[k].startOffset
                pairedInline += children[closes[k]].startOffset
            }
        }
        children.forEach { pairInline(it) }
    }
    fun visit(node: ASTNode) {
        when {
            node.type == MarkdownElementTypes.CODE_SPAN || node.type == MarkdownElementTypes.CODE_FENCE ||
                node.type == MarkdownElementTypes.CODE_BLOCK -> Unit
            node.type == MarkdownElementTypes.HTML_BLOCK -> {
                blocks += node.startOffset until node.endOffset
                countOpenHtml(htmlBlockText(node, text), open, finished = true)
            }
            node.type == MarkdownElementTypes.PARAGRAPH || node.children.any { it.type == MarkdownTokenTypes.HTML_TAG } -> {
                structural += structuralHtmlTags(node, text, open)
                pairInline(node)
            }
            else -> node.children.forEach { visit(it) }
        }
    }
    try {
        visit(parse(text))
    } catch (e: Exception) {
        android.util.Log.w("HtmlBlocks", "could not read the html of a message as drawn", e)
        return null
    } catch (e: StackOverflowError) {
        // A very deep tree (hostile nesting) overflows the parse or the walk.
        android.util.Log.w("HtmlBlocks", "the html of a message is nested too deep to read as drawn", e)
        return null
    }
    val result = BooleanArray(tokens.size)
    var b = 0
    var t = 0
    while (t < tokens.size) {
        while (b < blocks.size && blocks[b].last < tokens[t].range.first) b++
        val block = blocks.getOrNull(b)
        if (block == null || tokens[t].range.first !in block) {
            val m = tokens[t]
            val name = m.groups[2]?.value?.lowercase()
            result[t] = if (name == "span" || name == "font" || name == "a") m.range.first in pairedInline else m.range.first in structural
            t++
            continue
        }
        // The tokens of this HTML block, read as the tree builder reads them.
        var end = t
        while (end < tokens.size && tokens[end].range.first in block) end++
        val inBlock = tokens.subList(t, end)
        val lastClose = HashMap<String, Int>()
        for (m in inBlock) {
            if (m.groupValues[1] == "/") m.groups[2]?.value?.lowercase()?.let { lastClose[it] = m.range.first }
        }
        val inline = matchingCloses(Array(inBlock.size) { k -> inlineHtmlTag(inBlock[k].value) })
        // Each end tag's start, so a closing span/font/a finds its partner without a scan.
        val closesOne = BooleanArray(inBlock.size)
        for (k in inline.indices) if (inline[k] >= 0) closesOne[inline[k]] = true
        for (k in inBlock.indices) {
            val m = inBlock[k]
            val name = m.groups[2]?.value?.lowercase() ?: continue
            result[t + k] = when {
                name == "span" || name == "font" || name == "a" -> inline[k] >= 0 || closesOne[k]
                m.groupValues[1] == "/" -> true
                else -> !(name in MENTION_TAGS && followedByProse(text, m.range.last + 1) && (lastClose[name] ?: -1) < m.range.first)
            }
        }
        t = end
    }
    return result
}

/**
 * The tags and comments of [text] that [htmlAsDrawn] reads. A comment counts only when it ends
 * (`-->`), or, while the reply is being written, when it opens at the start of a line: an `<!--`
 * mentioned in prose with no end is text, and must not swallow the rest of the message.
 */
private fun drawnTokens(text: String, streaming: Boolean): List<MatchResult> {
    val out = ArrayList<MatchResult>()
    var at = 0
    while (at < text.length) {
        val m = HTML_TOKEN.find(text, at) ?: break
        if (m.groups[2] == null && !m.value.endsWith("-->") && !(streaming && atLineStart(text, m.range.first))) {
            at = m.range.first + 4
            continue
        }
        out += m
        at = m.range.last + 1
    }
    return out
}

/** True when only up to 3 spaces (or tabs) stand between [at] and the start of its line. */
private fun atLineStart(text: String, at: Int): Boolean {
    var i = at - 1
    var spaces = 0
    while (i >= 0 && (text[i] == ' ' || text[i] == '\t')) {
        i--
        spaces++
    }
    return spaces <= 3 && (i < 0 || text[i] == '\n')
}

/** True when [this] draws nothing: blank text, or a layout tag that holds only that. */
private fun HtmlPart.drawsNothing(): Boolean = when (this) {
    is HtmlText -> text.isBlank()
    is HtmlElement -> name in TRANSPARENT_TAGS && children.drawsNothing()
    is HtmlBlockRef -> false
}

internal fun List<HtmlPart>.drawsNothing(): Boolean = all { it.drawsNothing() }

/** True when [this] holds a block of the reply (written between its tags with blank lines around it). */
private fun HtmlPart.holdsRef(): Boolean = when (this) {
    is HtmlBlockRef -> true
    is HtmlElement -> children.any { it.holdsRef() }
    is HtmlText -> false
}

private val LINE_BREAKS = Regex("""\s*\n\s*""")

/**
 * A heading, list, list item, code block (<pre>) or quote written in HTML, as the Markdown it stands
 * for. MarkdownBlock then draws it with its own heading, list, code block and quote, and a link in it
 * (<a href>) through the same safe link handler as a Markdown link.
 */
internal fun lowerToMarkdown(element: HtmlElement): String = when (element.name) {
    "h1", "h2", "h3", "h4", "h5", "h6" ->
        "#".repeat(element.name[1] - '0') + " " + element.children.toHtmlSource().trim().replace(LINE_BREAKS, " ")
    "ul", "ol" -> listMarkdown(element)
    "li" -> "- " + indented(itemMarkdown(element), 2)
    "pre" -> codeFence(element.children.toHtmlSource())
    "blockquote" -> element.children.toHtmlSource().trim().lines().joinToString("\n") { line ->
        if (line.isBlank()) ">" else "> " + line.trim()
    }
    else -> element.children.toHtmlSource()
}

private fun listMarkdown(list: HtmlElement): String {
    val ordered = list.name == "ol"
    var number = list.attrs["start"]?.trim()?.toIntOrNull() ?: 1
    val out = StringBuilder()
    // The width of the last item's marker, 0 after loose text: a list written straight inside the
    // list (no <li> around it, as models often write a sub-list) belongs to the item above it.
    var marker = 0
    var afterText = false
    for (child in list.children) {
        if (child is HtmlElement && child.name == "li") {
            val bullet = if (ordered) "${number++}. " else "- "
            if (out.isNotEmpty()) out.append(if (afterText) "\n\n" else "\n")
            out.append(bullet).append(indented(itemMarkdown(child), bullet.length))
            marker = bullet.length
            afterText = false
        } else if (child is HtmlElement && (child.name == "ul" || child.name == "ol")) {
            val nested = listMarkdown(child)
            if (nested.isEmpty()) continue
            if (out.isNotEmpty()) out.append(if (afterText) "\n\n" else "\n")
            out.append(" ".repeat(marker)).append(indented(nested, marker))
        } else {
            // Text written in the list outside its items is kept, as a paragraph of its own.
            val lines = listOf(child).toHtmlSource().lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (out.isNotEmpty()) out.append("\n\n")
            out.append(lines.joinToString("\n"))
            marker = 0
            afterText = true
        }
    }
    return out.toString()
}

/** A list item's own text on its lines (HTML's indentation dropped), its nested lists below it. */
private fun itemMarkdown(item: HtmlElement): String {
    val out = StringBuilder()
    val text = StringBuilder()
    fun flushText() {
        val lines = text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isNotEmpty()) {
            if (out.isNotEmpty()) out.append('\n')
            out.append(lines.joinToString("\n"))
        }
        text.setLength(0)
    }
    for (part in item.children) {
        if (part is HtmlElement && (part.name == "ul" || part.name == "ol")) {
            flushText()
            if (out.isNotEmpty()) out.append('\n')
            out.append(listMarkdown(part))
        } else {
            text.append(listOf(part).toHtmlSource())
        }
    }
    flushText()
    return out.toString()
}

private fun indented(text: String, by: Int): String = text.replace("\n", "\n" + " ".repeat(by))

/** A <pre> (with or without a <code class="language-x"> inside) as a fenced code block. */
private fun codeFence(raw: String): String {
    val (language, code) = preCode(raw)
    var run = 3
    var i = 0
    while (i < code.length) {
        if (code[i] == '`') {
            var j = i
            while (j < code.length && code[j] == '`') j++
            run = maxOf(run, j - i + 1)
            i = j
        } else {
            i++
        }
    }
    val fence = "`".repeat(run)
    return "$fence$language\n$code\n$fence"
}

/**
 * A <pre>'s text as the code drawn for it: its language and its code, a whole <code ...> tag around
 * it taken off and its character references read.
 */
private fun preCode(raw: String): Pair<String, String> {
    var language = ""
    var code = raw
    val trimmed = raw.trim()
    // Only a whole <code ...> tag: one whose `>` has not come yet (a stopped or stalled reply) is
    // kept as code, as written.
    val end = trimmed.indexOf('>')
    if (trimmed.startsWith("<code", ignoreCase = true) && trimmed.length > 5 && (trimmed[5] == '>' || trimmed[5].isWhitespace()) && end >= 5) {
        language = htmlAttributes(trimmed.substring(5, end))["class"].orEmpty().split(' ')
            .firstNotNullOfOrNull { name -> name.removePrefix("language-").takeIf { name.startsWith("language-") } ?: name.removePrefix("lang-").takeIf { name.startsWith("lang-") } }
            .orEmpty()
        code = trimmed.substring(end + 1)
        if (code.endsWith("</code>", ignoreCase = true)) code = code.dropLast(7)
    }
    code = decodeBasicEntities(code).removePrefix("\r").removePrefix("\n").trimEnd()
    return language to code
}

/** True when a layout tag asks for its content centred: <center>, align="center" or text-align: center. */
internal fun HtmlElement.centered(): Boolean =
    name == "center" ||
        attrs["align"]?.trim().equals("center", ignoreCase = true) ||
        attrs["style"]?.let { cssDeclarations(it)["text-align"] }?.trim().equals("center", ignoreCase = true)

/** [this] written back as source: the text inside a cell or a summary, read as Markdown. */
internal fun List<HtmlPart>.toHtmlSource(): String = buildString { appendSource(this@toHtmlSource) }

private fun StringBuilder.appendSource(parts: List<HtmlPart>) {
    parts.forEach { part ->
        when (part) {
            is HtmlText -> append(part.text)
            is HtmlElement -> {
                append(part.open)
                if (part.name !in VOID_TAGS) {
                    appendSource(part.children)
                    // A <details> still being written is written back open: with an end tag it
                    // was never given, the cell or list it is in would draw it shut while it comes.
                    if (part.closed || part.name != "details") append("</").append(part.name).append('>')
                }
            }
            is HtmlBlockRef -> Unit
        }
    }
}

/** An HTML table's cells as Markdown source: its head row, its other rows, and its caption. */
internal class HtmlTableCells(val caption: String?, val header: List<String>, val rows: List<List<String>>)

/**
 * The cells of an HTML <table>, each as Markdown source. The head row is the first row of <thead>,
 * else the table's first row. Rows are padded to the widest one; null when there is no cell yet.
 */
internal fun htmlTableCells(table: HtmlElement): HtmlTableCells? {
    var caption: String? = null
    val headRows = ArrayList<List<HtmlElement>>()
    val bodyRows = ArrayList<List<HtmlElement>>()
    val looseCells = ArrayList<HtmlElement>()
    fun cellsOf(row: HtmlElement) = row.children.filterIsInstance<HtmlElement>().filter { it.name == "td" || it.name == "th" }
    fun endLooseRow() {
        if (looseCells.isEmpty()) return
        bodyRows += looseCells.toList()
        looseCells.clear()
    }
    for (child in table.children) {
        if (child !is HtmlElement) continue
        when (child.name) {
            "caption" -> caption = child.children.toHtmlSource().trim()
            "thead" -> {
                endLooseRow()
                child.children.filterIsInstance<HtmlElement>().filter { it.name == "tr" }.forEach { headRows += cellsOf(it) }
            }
            "tbody", "tfoot" -> {
                endLooseRow()
                child.children.filterIsInstance<HtmlElement>().filter { it.name == "tr" }.forEach { bodyRows += cellsOf(it) }
            }
            "tr" -> {
                endLooseRow()
                bodyRows += cellsOf(child)
            }
            // Cells written with no row around them make one row.
            "td", "th" -> looseCells += child
        }
    }
    endLooseRow()
    val header: List<HtmlElement>
    val body: List<List<HtmlElement>>
    when {
        headRows.isNotEmpty() -> {
            header = headRows.first()
            body = headRows.drop(1) + bodyRows
        }
        bodyRows.isNotEmpty() -> {
            header = bodyRows.first()
            body = bodyRows.drop(1)
        }
        else -> return null
    }
    val columns = maxOf(header.size, body.maxOfOrNull { it.size } ?: 0)
    if (columns == 0) return null
    fun texts(cells: List<HtmlElement>) = List(columns) { c -> cells.getOrNull(c)?.children?.toHtmlSource()?.trim().orEmpty() }
    return HtmlTableCells(caption, texts(header), body.map(::texts))
}

/**
 * What a <table> holds outside its cells and caption (a note before the first row, text between
 * rows, a block of the reply written between them): a browser draws it above the table, and so does
 * this renderer; it used to be dropped. Text that is only tags drawn as text elsewhere (<colgroup>)
 * is left out.
 */
internal fun htmlOutsideCells(table: HtmlElement): List<HtmlPart> {
    val out = ArrayList<HtmlPart>()
    fun visit(parts: List<HtmlPart>) {
        for (part in parts) {
            when (part) {
                is HtmlText -> if (HTML_TOKEN.replace(part.text, "").isNotBlank()) out += part
                is HtmlBlockRef -> out += part
                is HtmlElement -> when (part.name) {
                    "td", "th", "caption" -> Unit
                    "thead", "tbody", "tfoot", "tr" -> visit(part.children)
                    else -> out += part
                }
            }
        }
    }
    visit(table.children)
    return out
}

/** True when a cell or the caption of this table holds a block of the reply (blank lines in it). */
private fun HtmlElement.cellsHoldRef(): Boolean = children.any { part ->
    part is HtmlElement && when (part.name) {
        "td", "th", "caption" -> part.holdsRef()
        "thead", "tbody", "tfoot", "tr" -> part.cellsHoldRef()
        else -> false
    }
}

/** A table as GFM Markdown, for copying. */
internal fun gfmTable(header: List<String>, rows: List<List<String>>): String = buildString {
    fun cell(text: String) = text.replace("\r", "").replace("\n", "<br>").replace("|", "\\|")
    append(header.joinToString(" | ", "| ", " |") { cell(it) }).append('\n')
    append(header.joinToString(" | ", "| ", " |") { "---" })
    rows.forEach { row -> append('\n').append(row.joinToString(" | ", "| ", " |") { cell(it) }) }
}

/** How far a <progress> is, 0 to 1: value over max (max is 1 when not given, as in HTML). */
internal fun progressFraction(attrs: Map<String, String>): Float {
    val max = attrs["max"]?.trim()?.toFloatOrNull()?.takeIf { it > 0f && it.isFinite() } ?: 1f
    val value = attrs["value"]?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
    return (value / max).coerceIn(0f, 1f)
}

/**
 * Blocks [from] to [to] of a reply, drawn as one: a <details> opened in block [from] holds the
 * blocks after it until the block that closes it, or (while it is being written) to the end.
 * Written the GitHub way, with blank lines around its Markdown, a <details> is several blocks. So is
 * a <table> with a blank line between its rows, up to its end tag: it used to be drawn as a table of
 * the rows before the blank line and the rest as loose text.
 */
internal class HtmlRun(val from: Int, val to: Int, val parts: List<HtmlPart>)

private fun ShownBlock.leadNode(): ASTNode? =
    nodes.firstOrNull { it.type != MarkdownTokenTypes.EOL && it.type != MarkdownTokenTypes.WHITE_SPACE }

/** True when the block starts with an HTML block (read without copying its text). */
private fun ShownBlock.hasHtmlLead(): Boolean = leadNode()?.type == MarkdownElementTypes.HTML_BLOCK

private fun ShownBlock.htmlSource(): String? {
    val lead = leadNode() ?: return null
    return if (lead.type == MarkdownElementTypes.HTML_BLOCK) content.substring(lead.startOffset, lead.endOffset) else null
}

/** The block's own text (a block still being written is read against the reply's tail). */
private fun ShownBlock.ownText(): String = content.substring((start - contentStart).coerceIn(0, content.length))

/**
 * How many [tag] elements are open after [block], from [depth] before it: its HTML, or (for any
 * other block) the closing tags in it that end one (a pair or a lone mention in prose changes nothing).
 */
private fun depthAfter(block: ShownBlock, tag: String, depth: Int, streaming: Boolean): Int {
    val open = HashMap<String, Int>()
    if (depth > 0) open[tag] = depth
    val html = block.htmlSource()
    if (html != null) {
        countOpenHtml(html, open, finished = !(streaming && block.live))
    } else if (depth > 0) {
        block.nodes.forEach { structuralHtmlTags(it, block.content, open) }
    }
    return open[tag] ?: 0
}

/**
 * True when [block] (not HTML) ends the run's [tag], [depth] of them open before it, with words
 * after that closing tag ("The body.</details> And more."): those words are not in the run.
 */
private fun closesMidParagraph(block: ShownBlock, tag: String, depth: Int): Boolean {
    val open = hashMapOf(tag to depth)
    val structural = HashSet<Int>()
    block.nodes.forEach { structural += structuralHtmlTags(it, block.content, open) }
    val closer = structural.filter { block.content.startsWith("</$tag", it, ignoreCase = true) }.maxOrNull() ?: return false
    val end = block.content.indexOf('>', closer)
    return end >= 0 && block.content.substring(end + 1).isNotBlank()
}

/**
 * The <details> (and tables) of a reply that run over several of its blocks (parsed off the main
 * thread). [streaming]: the reply is being written, so its last block may still close its tags.
 * [memo]: what an earlier parse of the same reply found in its finished blocks, used again.
 */
internal fun htmlRunsOf(blocks: List<ShownBlock>, streaming: Boolean = false, memo: HtmlScanMemo? = null): List<HtmlRun> {
    val finished = finishedCount(blocks)
    val runs = ArrayList<HtmlRun>(0)
    var i = 0
    var same = 0
    if (memo != null) {
        // The runs an earlier parse found, ending in blocks that are still the same, are kept.
        same = samePrefix(memo.runBlocks, blocks)
        for (run in memo.runs) {
            if (run.to >= same) break
            runs += run
        }
        i = minOf(memo.runsFrom, same, memo.runs.getOrNull(runs.size)?.from ?: Int.MAX_VALUE)
    }
    // Blocks before [settled] are read for good: finished, and in a run that ended, or in none.
    var settled = i
    var settledRuns = runs.size
    var pending: PendingRun? = null
    while (i < blocks.size) {
        val first = blocks[i]
        val html = first.htmlSource()
        val opened = HashMap<String, Int>()
        if (html != null) countOpenHtml(html, opened, finished = !(streaming && first.live))
        if (memo != null) memo.blocksRead++
        val tag = when {
            (opened["details"] ?: 0) > 0 -> "details"
            (opened["table"] ?: 0) > 0 -> "table"
            else -> null
        }
        if (tag == null) {
            i++
            if (settled == i - 1 && i <= finished) settled = i
            continue
        }
        // An open run an earlier parse read up to a block that is still the same goes on from there:
        // a tick reads only the blocks after it, not the whole run again.
        val kept = memo?.pending?.takeIf { it.start == i && it.tag == tag && it.scannedTo < same }
        var depth = kept?.depth ?: (opened[tag] ?: 0)
        var j = kept?.scannedTo ?: i
        var depthBeforeLast = 0
        // The last finished block read, and the depth after it: where the next parse may go on from.
        var lastFinished = if (kept != null) kept.scannedTo else if (i < finished) i else -1
        var lastFinishedDepth = depth
        while (depth > 0 && j < blocks.lastIndex) {
            j++
            depthBeforeLast = depth
            depth = depthAfter(blocks[j], tag, depth, streaming)
            if (memo != null) memo.blocksRead++
            if (j < finished) {
                lastFinished = j
                lastFinishedDepth = depth
            }
        }
        // A table never closed holds nothing after it: the prose after a forgotten </table> stays
        // where it is. (A <details> still being written holds the rest, as it always did.)
        if (tag == "table" && depth > 0) {
            if (settled == i && lastFinished >= i) pending = PendingRun(i, tag, lastFinished, lastFinishedDepth, null)
            i++
            continue
        }
        val endsMidParagraph = depth == 0 && j > i && blocks[j].htmlSource() == null &&
            closesMidParagraph(blocks[j], tag, depthBeforeLast)
        val settles = depth == 0 && j < finished && settled == i
        // An open run keeps the builder's state after its last finished block for the next parse.
        val snapshotAt = if (!settles && settled == i) lastFinished else -1
        val resume = kept?.builder
        val built = buildRun(blocks, i, j, endsMidParagraph, streaming, resume, kept?.scannedTo ?: -1, snapshotAt, memo)
        runs += HtmlRun(i, j, built.parts)
        if (settles) {
            settled = j + 1
            settledRuns = runs.size
        } else if (snapshotAt >= i) {
            pending = PendingRun(i, tag, snapshotAt, lastFinishedDepth, built.snapshot)
        }
        i = j + 1
    }
    memo?.keepRuns(blocks.subList(0, finished).toList(), runs.subList(0, settledRuns).toList(), settled, pending)
    return runs
}

/** A run's pieces, and the builder's state after its block snapshotAt (null when none was asked for). */
private class BuiltRun(val parts: List<HtmlPart>, val snapshot: HtmlTreeBuilder?)

/**
 * The pieces of the run of blocks [from] to [to]; [endsMidParagraph]: its last block is a paragraph
 * with words after the run's end tag. With [resume] (the state after block [resumeAfter] of the same
 * run) only the blocks after it are read. [snapshotAt]: the block after which to keep the state.
 */
private fun buildRun(
    blocks: List<ShownBlock>,
    from: Int,
    to: Int,
    endsMidParagraph: Boolean,
    streaming: Boolean,
    resume: HtmlTreeBuilder? = null,
    resumeAfter: Int = -1,
    snapshotAt: Int = -1,
    memo: HtmlScanMemo? = null,
): BuiltRun {
    val builder = resume?.copy() ?: HtmlTreeBuilder()
    var snapshot: HtmlTreeBuilder? = if (resume != null && snapshotAt == resumeAfter) resume else null
    val start = if (resume != null) resumeAfter + 1 else from
    for (k in start..to) {
        val block = blocks[k]
        val source = block.htmlSource() ?: if (k == to && endsMidParagraph) block.ownText() else null
        if (source == null) {
            builder.ref(k)
            // A closing tag written at the end of its paragraph ("...</details>", "...</div>")
            // ends what it closes here.
            val open = builder.openCounts()
            val before = HashMap(open)
            block.nodes.forEach { structuralHtmlTags(it, block.content, open) }
            for ((name, count) in before) repeat(count - (open[name] ?: 0)) { builder.close(name) }
        } else {
            // An HTML block, or the paragraph that ends the run with words after its end tag: read
            // as HTML, so those words land after the run instead of inside it.
            if (k > from) builder.text("\n\n")
            builder.startBlock()
            builder.feed(source)
            // Each block of the run by itself: a finished one's lone mentions go back to text.
            builder.settleMentions(finished = !(streaming && block.live))
        }
        if (memo != null) memo.blocksRead++
        if (k == snapshotAt) snapshot = builder.copy()
    }
    return BuiltRun(builder.build(), snapshot)
}

/** The reply's blocks a run holds, drawn as every other block of the reply (with their fade and caret). */
internal class HtmlRefs(val blocks: List<ShownBlock>, val streamOf: (ShownBlock) -> BlockStream?, val openBefore: List<OpenHtml>)

/** An HTML block's pieces, one under the other, with the reply's block gap between them. */
@Composable
internal fun HtmlParts(
    parts: List<HtmlPart>,
    onClickCitation: (String) -> Unit,
    refs: HtmlRefs?,
    modifier: Modifier = Modifier,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
) {
    val shown = parts.filterNot { it.drawsNothing() }
    // Paragraphs drawn inside HTML carry no stream of their own: they count as still being written
    // while the reply is (see Paragraph), so a <span> or <a> waiting for its end tag is not shown.
    CompositionLocalProvider(LocalInsideHtml provides true) {
        Column(modifier = modifier, horizontalAlignment = horizontalAlignment) {
            shown.fastForEachIndexed { index, part ->
                val last = index == shown.lastIndex
                val gap = if (last) 0.dp else ReadingSpacing.block
                when (part) {
                    is HtmlText -> HtmlMarkdown(text = part.text, onClickCitation = onClickCitation, modifier = Modifier.padding(bottom = gap))
                    is HtmlElement -> HtmlElementBlock(element = part, onClickCitation = onClickCitation, refs = refs, modifier = Modifier.padding(bottom = gap))
                    is HtmlBlockRef -> if (refs != null) {
                        val block = refs.blocks.getOrNull(part.index)
                        if (block != null) {
                            val before = shown.getOrNull(index - 1)
                            val previous = when (before) {
                                null -> null
                                is HtmlBlockRef -> refs.blocks.getOrNull(before.index)?.leadType()
                                else -> MarkdownElementTypes.HTML_BLOCK
                            }
                            key(block.start) {
                                // A block of the reply itself, with its own stream.
                                CompositionLocalProvider(LocalInsideHtml provides false) {
                                    ShownMarkdownBlock(
                                        block = block,
                                        stream = refs.streamOf(block),
                                        place = BlockPlace(previous = previous, hasNext = !last),
                                        onClickCitation = onClickCitation,
                                        openHtml = refs.openBefore.getOrNull(part.index) ?: OpenHtml.NONE,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * How many HTML blocks, and Markdown texts inside HTML, were parsed while drawing; a reply being
 * written has them parsed off the main thread, so none (tests check it).
 */
@VisibleForTesting
internal var htmlParsesInComposition = 0
    private set

/** [parse], run while drawing, counted in [htmlParsesInComposition]. */
internal fun <T> parsedInComposition(parse: () -> T): T {
    htmlParsesInComposition++
    return parse()
}

/** Markdown source inside an HTML tag, parsed and drawn by MarkdownBlock's own blocks. */
@Composable
private fun HtmlMarkdown(text: String, onClickCitation: (String) -> Unit, modifier: Modifier = Modifier) {
    // In a reply being written, parsed with it off the main thread (parseShown); else here, once.
    val ready = LocalHtmlTexts.current[text]
    val shown = ready ?: remember(text) { parsedInComposition { parseCell(text) } }
    ShownMarkdownColumn(shown = shown, style = LocalTextStyle.current, modifier = modifier, onClickCitation = onClickCitation, streamOf = { null })
}

/** One line of Markdown (a summary), drawn as a paragraph. */
@Composable
private fun HtmlInline(text: String, onClickCitation: (String) -> Unit, modifier: Modifier = Modifier) {
    val node = remember(text) { parseInlineMarkdown(text, 0, text.length) }
    Paragraph(node = node, content = text, onClickCitation = onClickCitation, modifier = modifier)
}

@Composable
private fun HtmlElementBlock(element: HtmlElement, onClickCitation: (String) -> Unit, refs: HtmlRefs?, modifier: Modifier) {
    when (element.name) {
        "details" -> HtmlDetails(element = element, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
        "table" -> HtmlTable(element = element, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
        "progress" -> HtmlProgress(attrs = element.attrs, modifier = modifier)
        "img" -> HtmlImage(attrs = element.attrs, modifier = modifier)
        "hr" -> HorizontalDivider(
            modifier = modifier.padding(vertical = 8.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
            thickness = 0.5.dp,
        )
        in TRANSPARENT_TAGS -> HtmlLayout(element = element, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
        in MARKDOWN_TAGS -> HtmlLowered(element = element, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
        // A row, a cell or a summary outside its table or <details>: what it holds, as written.
        else -> HtmlParts(parts = element.children, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
    }
}

/**
 * A layout tag (<div>, <p>, <center>...): just what it holds. One that asks for centring is centred:
 * each piece in the middle of the line, and text set centred.
 */
@Composable
private fun HtmlLayout(element: HtmlElement, onClickCitation: (String) -> Unit, refs: HtmlRefs?, modifier: Modifier) {
    if (element.centered()) {
        ProvideTextStyle(LocalTextStyle.current.copy(textAlign = TextAlign.Center)) {
            HtmlParts(
                parts = element.children,
                onClickCitation = onClickCitation,
                refs = refs,
                modifier = modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            )
        }
    } else {
        HtmlParts(parts = element.children, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
    }
}

/**
 * A heading, a list, a code block or a quote written in HTML, drawn as the Markdown it stands for
 * ([lowerToMarkdown]); a heading that asks for centring is centred. One holding blocks of the reply
 * (blank lines inside it) is drawn as what it holds, so no word is lost.
 */
@Composable
private fun HtmlLowered(element: HtmlElement, onClickCitation: (String) -> Unit, refs: HtmlRefs?, modifier: Modifier) {
    if (element.holdsRef()) {
        HtmlParts(parts = element.children, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
        return
    }
    val source = remember(element) { lowerToMarkdown(element) }
    if (element.centered()) {
        ProvideTextStyle(LocalTextStyle.current.copy(textAlign = TextAlign.Center)) {
            Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                HtmlMarkdown(text = source, onClickCitation = onClickCitation)
            }
        }
    } else {
        HtmlMarkdown(text = source, onClickCitation = onClickCitation, modifier = modifier)
    }
}

/**
 * A <details>: its summary is a row to tap; what it holds shows below it while open. One whose end
 * tag has not come yet is open, so what is being written can be read; once closed it takes its
 * default (shut, unless written `open`). A tap overrides either. A summary that holds blocks of the
 * reply (blank lines inside it) keeps its text before them as the title; the rest shows in the body.
 */
@Composable
private fun HtmlDetails(element: HtmlElement, onClickCitation: (String) -> Unit, refs: HtmlRefs?, modifier: Modifier) {
    val summary = element.children.firstOrNull { it is HtmlElement && it.name == "summary" } as HtmlElement?
    val summaryParts = summary?.children.orEmpty()
    val split = summaryParts.indexOfFirst { it.holdsRef() }.let { if (it < 0) summaryParts.size else it }
    val body = summaryParts.subList(split, summaryParts.size) + element.children.filter { it !== summary }
    val title = summaryParts.subList(0, split).toHtmlSource().trim().ifEmpty { stringResource(R.string.markdown_details) }
    // A tap is kept for this <details> (its tag and title), not for the place it is drawn in: a
    // reply drawn again different (another version, an edit) does not hand it to another one.
    var chosen by rememberSaveable(element.open, title) { mutableStateOf<Boolean?>(null) }
    // "Search this chat" opens one whose hidden part has the words it looks for (it used to step to
    // a match the reader could not see), until he shuts it.
    val query = LocalChatSearch.current?.query?.trim().orEmpty()
    // Read only while a search is open: comparing the whole element on every frame of a details
    // being written cost a walk of it per tick.
    val found = query.isNotEmpty() && remember(element, refs?.blocks, query) { detailsHides(body, refs, query) }
    var chosenWhileFound by remember(query) { mutableStateOf<Boolean?>(null) }
    // Kept: one never closed stays open after the reply ends too. Everything after its start tag is
    // inside it, and drawn shut that would all hide behind one row.
    val open = if (found) chosenWhileFound ?: true else chosen ?: (!element.closed || "open" in element.attrs)
    val label = stringResource(if (open) R.string.markdown_details_hide else R.string.markdown_details_show)
    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClickLabel = label, role = Role.Button) {
                    if (found) {
                        chosenWhileFound = !open
                    } else {
                        chosen = !open
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (open) HugeIcons.ArrowDown01 else HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(DETAILS_GAP))
            ProvideTextStyle(LocalTextStyle.current.copy(fontWeight = FontWeight.SemiBold)) {
                HtmlInline(text = title, onClickCitation = onClickCitation)
            }
        }
        if (open) {
            HtmlParts(
                parts = body,
                onClickCitation = onClickCitation,
                refs = refs,
                modifier = Modifier.padding(start = 18.dp + DETAILS_GAP, bottom = 4.dp),
            )
        }
    }
}

private val DETAILS_GAP: Dp = 6.dp

/** True when the hidden part of a <details> ([body], and the reply's blocks it holds) has [query] in its words. */
internal fun detailsHides(body: List<HtmlPart>, refs: HtmlRefs?, query: String): Boolean {
    val text = StringBuilder()
    fun collect(parts: List<HtmlPart>) {
        for (part in parts) {
            when (part) {
                is HtmlText -> text.append(part.text).append('\n')
                is HtmlElement -> if (part.holdsRef()) collect(part.children) else text.append(listOf(part).toHtmlSource()).append('\n')
                is HtmlBlockRef -> refs?.blocks?.getOrNull(part.index)?.let { block ->
                    text.append(block.content, (block.start - block.contentStart).coerceIn(0, block.content.length), block.content.length).append('\n')
                }
            }
        }
    }
    collect(body)
    // Linear: this runs while drawing, and the full read as drawn parses the Markdown.
    return text.toString().stripMarkdown(parseHtml = false).contains(query, ignoreCase = true)
}

/**
 * The Markdown texts [HtmlParts] draws for [parts] as blocks of their own ([HtmlMarkdown]): the text
 * between tags, and what a heading, list, code or quote written in HTML stands for.
 */
internal fun htmlMarkdownTexts(parts: List<HtmlPart>, out: MutableSet<String>) {
    for (part in parts) {
        when (part) {
            is HtmlText -> if (part.text.isNotBlank()) out += part.text
            is HtmlElement -> if (part.name in MARKDOWN_TAGS && !part.holdsRef()) {
                out += lowerToMarkdown(part)
            } else {
                // A table's caption is drawn as HtmlTable reads it: trimmed.
                if (part.name == "table") htmlTableCells(part)?.caption?.takeIf { it.isNotBlank() }?.let { out += it }
                htmlMarkdownTexts(part.children, out)
            }
            is HtmlBlockRef -> Unit
        }
    }
}

/**
 * An HTML block's own text. Inside a quote or a list its lines carry the quote's `>` and the item's
 * indent (white-space nodes of the block): they are not its text, and read again as Markdown they
 * drew a quote inside the quote, an indented code block or a summary starting "> ".
 */
internal fun htmlBlockText(node: ASTNode, content: String): String {
    if (node.children.none { it.type == MarkdownTokenTypes.WHITE_SPACE }) return content.substring(node.startOffset, node.endOffset)
    val out = StringBuilder(node.endOffset - node.startOffset)
    node.children.forEach { if (it.type != MarkdownTokenTypes.WHITE_SPACE) out.append(content, it.startOffset, it.endOffset) }
    return out.toString()
}

/**
 * The pieces of every HTML block in [nodes] (code left out), by where each starts in [content]: the
 * block still being written, parsed off the main thread with the rest of the reply (it used to be
 * parsed in composition, on every tick). Null when it has none.
 */
internal fun liveHtmlParts(nodes: List<ASTNode>, content: String): Map<Int, List<HtmlPart>>? {
    var out: HashMap<Int, List<HtmlPart>>? = null
    fun visit(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK -> Unit
            MarkdownElementTypes.HTML_BLOCK -> {
                val map = out ?: HashMap<Int, List<HtmlPart>>().also { out = it }
                map[node.startOffset] = htmlParts(htmlBlockText(node, content), finished = false)
            }
            else -> node.children.forEach { visit(it) }
        }
    }
    nodes.forEach { visit(it) }
    return out
}

@Composable
private fun HtmlTable(element: HtmlElement, onClickCitation: (String) -> Unit, refs: HtmlRefs?, modifier: Modifier) {
    val cells = remember(element) { htmlTableCells(element) }
    // No row yet (or none at all), or cells holding blocks of the reply (blank lines in a cell): what
    // it holds, so no word is lost.
    if (cells == null || element.cellsHoldRef()) {
        HtmlParts(parts = element.children, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
        return
    }
    val outside = remember(element) { htmlOutsideCells(element) }
    val tableMarkdown = remember(cells) { gfmTable(cells.header, cells.rows) }
    Column(modifier = modifier) {
        if (outside.isNotEmpty()) {
            HtmlParts(parts = outside, onClickCitation = onClickCitation, refs = refs, modifier = Modifier.padding(bottom = 4.dp))
        }
        cells.caption?.takeIf { it.isNotBlank() }?.let { caption ->
            HtmlMarkdown(text = caption, onClickCitation = onClickCitation, modifier = Modifier.padding(bottom = 4.dp))
        }
        ReplyTable(
            headerCells = cells.header,
            rows = cells.rows,
            tableMarkdown = tableMarkdown,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    }
}

/** A <progress> bar: as wide as its width asks (a percentage, or px as dp), else the full line. */
@Composable
internal fun HtmlProgress(attrs: Map<String, String>, modifier: Modifier = Modifier) {
    val fraction = progressFraction(attrs)
    LinearProgressIndicator(
        progress = { fraction },
        modifier = modifier.progressWidth(attrs).padding(vertical = 6.dp),
    )
}

private fun Modifier.progressWidth(attrs: Map<String, String>): Modifier {
    val written = (attrs["style"]?.let { cssDeclarations(it)["width"] } ?: attrs["width"])?.trim()?.lowercase().orEmpty()
    val percent = if (written.endsWith("%")) written.removeSuffix("%").trim().toFloatOrNull() else null
    val length = if (percent == null) written.removeSuffix("px").trim().toFloatOrNull() else null
    return when {
        percent != null && percent > 0f -> fillMaxWidth((percent / 100f).coerceIn(0.05f, 1f))
        length != null && length > 0f -> width(length.coerceIn(24f, 600f).dp)
        else -> fillMaxWidth()
    }
}

/** An <img>: a reply image like any other (a remote one waits for a tap). */
@Composable
internal fun HtmlImage(attrs: Map<String, String>, modifier: Modifier = Modifier) {
    val src = attrs["src"]?.trim().orEmpty()
    if (src.isEmpty()) return
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        GatedMarkdownImage(url = src, contentDescription = attrs["alt"]?.takeIf { it.isNotBlank() })
    }
}
