package me.rerere.rikkahub.ui.components.richtext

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
    for (m in HTML_TOKEN.findAll(html)) {
        val name = m.groups[2]?.value?.lowercase() ?: continue
        if (name !in CONTAINER_TAGS) continue
        when {
            m.groupValues[1] == "/" -> open.release(name)
            finished && followedByProse(html, m.range.last + 1) -> Unit
            else -> open[name] = (open[name] ?: 0) + 1
        }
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
internal fun htmlOpenBefore(blocks: List<ShownBlock>, streaming: Boolean = false): List<OpenHtml> {
    if (blocks.none { it.htmlSource() != null }) return emptyList()
    val open = HashMap<String, Int>()
    var any = false
    val out = ArrayList<OpenHtml>(blocks.size)
    for (block in blocks) {
        if (open.isEmpty()) {
            out += OpenHtml.NONE
        } else {
            out += OpenHtml(HashMap(open))
            any = true
        }
        val html = block.htmlSource()
        if (html != null) {
            countOpenHtml(html, open, finished = !(streaming && block.live))
        } else if (open.isNotEmpty()) {
            block.nodes.forEach { structuralHtmlTags(it, block.content, open) }
        }
    }
    return if (any) out else emptyList()
}

/** Builds the pieces of an HTML block from its tags and text, closing what HTML lets a writer leave open. */
private class HtmlTreeBuilder {
    private class Open(val name: String, val attrs: Map<String, String>, val open: String, val prose: Boolean) {
        val children = ArrayList<HtmlPart>()
    }

    private val root = ArrayList<HtmlPart>()
    private val stack = ArrayList<Open>()
    private val pending = StringBuilder()

    /** The fewest elements open since [startBlock]: what is above it was opened in this block. */
    private var lowWater = 0

    private fun current(): MutableList<HtmlPart> = stack.lastOrNull()?.children ?: root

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
        var at = 0
        while (true) {
            val m = HTML_TOKEN.find(html, at) ?: break
            if (m.range.first > at) text(html.subSequence(at, m.range.first))
            at = m.range.last + 1
            val name = m.groups[2]?.value?.lowercase()
            when {
                name == null -> Unit // a comment: not drawn
                name !in HTML_BLOCK_TAGS -> text(m.value)
                m.groupValues[1] == "/" -> close(name)
                // A <pre> holds its text as written: tags in it are code, not structure.
                name == "pre" -> at = rawElement(html, at, m)
                else -> open(name, htmlAttributes(m.groupValues[3]), m.value, followedByProse(html, at))
            }
        }
        if (at < html.length) text(html.subSequence(at, html.length))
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

    /** Opens [name]; false (and the tag stays text) when MAX_HTML_DEPTH elements are open already. */
    private fun open(name: String, attrs: Map<String, String>, raw: String, prose: Boolean): Boolean {
        if (name !in VOID_TAGS && stack.size >= MAX_HTML_DEPTH) {
            text(raw)
            return false
        }
        flushText()
        // A new row, cell or list item ends the one still open (HTML lets their end tags out).
        when (name) {
            "tr" -> closeOpen(setOf("tr"), stopAt = setOf("table", "thead", "tbody", "tfoot"))
            "td", "th" -> closeOpen(setOf("td", "th"), stopAt = setOf("tr", "table"))
            "thead", "tbody", "tfoot" -> closeOpen(setOf("thead", "tbody", "tfoot"), stopAt = setOf("table"))
            "li" -> closeOpen(setOf("li"), stopAt = setOf("ul", "ol"))
        }
        if (name in VOID_TAGS) current() += HtmlElement(name, attrs, emptyList(), raw) else stack += Open(name, attrs, raw, prose)
        return true
    }

    /** An end tag closes its element and what is still open inside it; one with nothing to close is left out. */
    fun close(name: String) {
        val at = stack.indexOfLast { it.name == name }
        if (at < 0) return
        flushText()
        while (stack.size > at) pop(closed = true)
    }

    private fun closeOpen(names: Set<String>, stopAt: Set<String>) {
        for (i in stack.indices.reversed()) {
            val name = stack[i].name
            if (name in names) {
                while (stack.size > i) pop(closed = true)
                return
            }
            if (name in stopAt) return
        }
    }

    private fun pop(closed: Boolean) {
        val top = stack.removeAt(stack.lastIndex)
        lowWater = minOf(lowWater, stack.size)
        current() += HtmlElement(top.name, top.attrs, top.children.toList(), top.open, closed)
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
            val into = current()
            for (piece in listOf<HtmlPart>(HtmlText(top.open)) + top.children) {
                val last = into.lastOrNull()
                if (piece is HtmlText && last is HtmlText) into[into.lastIndex] = HtmlText(last.text + piece.text) else into += piece
            }
        }
    }

    /** The pieces; an element still open (a reply being written) ends where the text does. */
    fun build(finished: Boolean = false): List<HtmlPart> {
        settleMentions(finished)
        flushText()
        while (stack.isNotEmpty()) pop(closed = false)
        return root.toList()
    }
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
internal fun htmlAsDrawn(text: String, streaming: Boolean = false): String {
    if ('<' !in text) return text
    val tokens = drawnTokens(text, streaming)
    if (tokens.isEmpty()) return text
    val opens = HashMap<String, Int>()
    val closes = HashMap<String, Int>()
    for (m in tokens) {
        val name = m.groups[2]?.value?.lowercase() ?: continue
        val counts = if (m.groupValues[1] == "/") closes else opens
        counts[name] = (counts[name] ?: 0) + 1
    }
    val out = StringBuilder(text.length)
    var at = 0
    for (m in tokens) {
        out.append(text, at, m.range.first)
        at = m.range.last + 1
        val name = m.groups[2]?.value?.lowercase()
        val paired = name != null && (opens[name] ?: 0) > 0 && (closes[name] ?: 0) > 0
        out.append(
            when {
                name == null -> ""
                name == "br" -> "\n"
                name in BARE_STYLE_TAGS -> if (m.groupValues[3].isBlank()) "" else m.value
                name == "span" || name == "font" || name == "a" -> if (paired) "" else m.value
                name == "hr" -> "\n"
                name == "img" || name == "progress" -> if (inlineHtmlWidget(m.value) != null || paired) "" else m.value
                name in HTML_BLOCK_TAGS -> if (paired) "\n" else m.value
                else -> m.value
            },
        )
    }
    out.append(text, at, text.length)
    return out.toString()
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
    return list.children.filterIsInstance<HtmlElement>().filter { it.name == "li" }.joinToString("\n") { item ->
        val marker = if (ordered) "${number++}. " else "- "
        marker + indented(itemMarkdown(item), marker.length)
    }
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
                    append("</").append(part.name).append('>')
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
 * Written the GitHub way, with blank lines around its Markdown, a <details> is several blocks.
 */
internal class HtmlRun(val from: Int, val to: Int, val parts: List<HtmlPart>)

private fun ShownBlock.leadNode(): ASTNode? =
    nodes.firstOrNull { it.type != MarkdownTokenTypes.EOL && it.type != MarkdownTokenTypes.WHITE_SPACE }

private fun ShownBlock.htmlSource(): String? {
    val lead = leadNode() ?: return null
    return if (lead.type == MarkdownElementTypes.HTML_BLOCK) content.substring(lead.startOffset, lead.endOffset) else null
}

/**
 * How many <details> are open after [block], from [depth] before it: its HTML, or (for any other
 * block) the closing tags in it that end one (a pair or a lone mention in prose changes nothing).
 */
private fun detailsDepthAfter(block: ShownBlock, depth: Int, streaming: Boolean): Int {
    val open = HashMap<String, Int>()
    if (depth > 0) open["details"] = depth
    val html = block.htmlSource()
    if (html != null) {
        countOpenHtml(html, open, finished = !(streaming && block.live))
    } else if (depth > 0) {
        block.nodes.forEach { structuralHtmlTags(it, block.content, open) }
    }
    return open["details"] ?: 0
}

/**
 * The <details> of a reply that run over several of its blocks (parsed off the main thread).
 * [streaming]: the reply is being written, so its last block may still close its tags.
 */
internal fun htmlRunsOf(blocks: List<ShownBlock>, streaming: Boolean = false): List<HtmlRun> {
    val runs = ArrayList<HtmlRun>(0)
    var i = 0
    while (i < blocks.size) {
        var depth = detailsDepthAfter(blocks[i], 0, streaming)
        if (depth == 0 || blocks[i].htmlSource() == null) {
            i++
            continue
        }
        var j = i
        while (depth > 0 && j < blocks.lastIndex) {
            j++
            val block = blocks[j]
            depth = detailsDepthAfter(block, depth, streaming)
        }
        val builder = HtmlTreeBuilder()
        for (k in i..j) {
            val block = blocks[k]
            val source = block.htmlSource()
            if (source == null) {
                builder.ref(k)
                // A closing tag written at the end of its paragraph ("...</details>", "...</div>")
                // ends what it closes here.
                val open = builder.openCounts()
                val before = HashMap(open)
                block.nodes.forEach { structuralHtmlTags(it, block.content, open) }
                for ((name, count) in before) repeat(count - (open[name] ?: 0)) { builder.close(name) }
            } else {
                if (k > i) builder.text("\n\n")
                builder.startBlock()
                builder.feed(source)
                // Each block of the run by itself: a finished one's lone mentions go back to text.
                builder.settleMentions(finished = !(streaming && block.live))
            }
        }
        runs += HtmlRun(i, j, builder.build())
        i = j + 1
    }
    return runs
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

/** Markdown source inside an HTML tag, parsed and drawn by MarkdownBlock's own blocks. */
@Composable
private fun HtmlMarkdown(text: String, onClickCitation: (String) -> Unit, modifier: Modifier = Modifier) {
    val shown = remember(text) { parseCell(text) }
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
    var chosen by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val open = chosen ?: (!element.closed || "open" in element.attrs)
    val label = stringResource(if (open) R.string.markdown_details_hide else R.string.markdown_details_show)
    val title = summaryParts.subList(0, split).toHtmlSource().trim().ifEmpty { stringResource(R.string.markdown_details) }
    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClickLabel = label, role = Role.Button) { chosen = !open },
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

@Composable
private fun HtmlTable(element: HtmlElement, onClickCitation: (String) -> Unit, refs: HtmlRefs?, modifier: Modifier) {
    val cells = remember(element) { htmlTableCells(element) }
    // No row yet (or none at all), or cells holding blocks of the reply (blank lines in a cell): what
    // it holds, so no word is lost.
    if (cells == null || element.holdsRef()) {
        HtmlParts(parts = element.children, onClickCitation = onClickCitation, refs = refs, modifier = modifier)
        return
    }
    val tableMarkdown = remember(cells) { gfmTable(cells.header, cells.rows) }
    Column(modifier = modifier) {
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
