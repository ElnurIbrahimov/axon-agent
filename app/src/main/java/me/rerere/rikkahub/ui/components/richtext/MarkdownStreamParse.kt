package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.runtime.Immutable
import org.intellij.markdown.ast.ASTNode

/** Only worth splitting when the stable prefix is at least this long. */
internal const val MARKDOWN_TAIL_PARSE_MIN_PREFIX = 512

/**
 * The last "\n\n" that can safely split streaming content into a stable prefix and a
 * small tail. Conservative by design: never around a boundary whose neighbouring lines are
 * list items / table rows / quotes (a split inside a loose list would restart numbering or
 * detach a loose continuation). Inside an open ```-fence there is no boundary: -1, unless
 * [beforeOpenFence], which returns the last boundary before the fence opened (the fence and
 * everything after it is then the tail). Returns -1 when no safe boundary exists.
 */
internal fun lastStableBoundary(content: String, beforeOpenFence: Boolean = false): Int {
    var fence = false
    var lastBoundary = -1
    var lineStart = 0
    var prevLine: String? = null
    while (lineStart <= content.length) {
        val nl = content.indexOf('\n', lineStart)
        val line = if (nl < 0) content.substring(lineStart) else content.substring(lineStart, nl)
        if (line.trimStart().startsWith("```")) fence = !fence
        if (!fence && line.isBlank() && nl >= 0) {
            val nextStart = nl + 1
            val nextNl = content.indexOf('\n', nextStart)
            val nextLine = if (nextNl < 0) content.substring(nextStart) else content.substring(nextStart, nextNl)
            if (!isContinuationLine(prevLine) && !isContinuationLine(nextLine)) {
                lastBoundary = nextStart
            }
        }
        prevLine = line
        if (nl < 0) break
        lineStart = nl + 1
    }
    return if (fence && !beforeOpenFence) -1 else lastBoundary
}

private fun isContinuationLine(line: String?): Boolean {
    val t = line?.trimStart().orEmpty()
    if (t.isEmpty()) return false
    if (t.startsWith("- ") || t.startsWith("* ") || t.startsWith("+ ")) return true
    if (t.startsWith(">") || t.startsWith("|")) return true
    val digits = t.takeWhile { it.isDigit() }
    return digits.isNotEmpty() && t.getOrNull(digits.length) == '.' && t.getOrNull(digits.length + 1) == ' '
}

/**
 * A finished top-level block of a reply: its own text and its parse, made off the main thread.
 * Equal by place and text (the tree follows from the text), so an unchanged block is skipped.
 */
@Immutable
internal class MarkdownPiece(val start: Int, val text: String, val tree: ASTNode) {
    override fun equals(other: Any?): Boolean = other is MarkdownPiece && other.start == start && other.text == text
    override fun hashCode(): Int = 31 * start + text.hashCode()
}

/**
 * The block still being written: its nodes, read against [content] (the reply's tail), which
 * begins at [contentStart] of the preprocessed reply.
 */
@Immutable
internal class LiveMarkdown(val start: Int, val content: String, val nodes: List<ASTNode>, val contentStart: Int = 0)

/**
 * What a reply draws: its finished blocks and the one still being written. [offsets] maps the
 * reply's own offsets (where its reveal marks are) to the preprocessed text the blocks come from.
 */
@Immutable
internal class MarkdownRender(
    val finished: List<MarkdownPiece>,
    val live: LiveMarkdown?,
    val hasHtml: Boolean,
    val offsets: MarkdownOffsets = MarkdownOffsets.IDENTITY,
) {
    companion object {
        val EMPTY = MarkdownRender(emptyList(), null, false)
    }
}

/**
 * One streaming reply's parsed stable prefix, reused across ticks. Mutated only by the reply's
 * single parse flow (or a fresh one per call).
 */
internal class MarkdownStreamState {
    var prefix: String = ""
    var pieces: List<MarkdownPiece> = emptyList()
    var prefixHasHtml: Boolean = false
}

/** Parses of finished blocks by their text; a finished block's text never changes. */
private val finishedBlockParses = object : LinkedHashMap<String, ASTNode>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ASTNode>?): Boolean = size > 512
}

private fun blockTree(text: String, parse: (String) -> ASTNode): ASTNode =
    synchronized(finishedBlockParses) { finishedBlockParses[text] } ?: parse(text).also { tree ->
        synchronized(finishedBlockParses) { finishedBlockParses[text] = tree }
    }

/** [text]'s blocks as finished pieces (the last one too), placed from [offset]. */
private fun piecesOf(text: String, offset: Int, parse: (String) -> ASTNode): List<MarkdownPiece> {
    if (text.isEmpty()) return emptyList()
    return topLevelBlocks(parse(text).children, text.length).map { block ->
        val own = text.substring(block.start, block.end)
        MarkdownPiece(offset + block.start, own, blockTree(own, parse))
    }
}

/**
 * Parses a reply for drawing, off the main thread: every finished block is parsed from its own
 * text, so drawing it parses nothing. While a reply streams, [state] keeps the part before the
 * last safe boundary: text appended past it is parsed on its own, and each tick re-parses only
 * the tail (the whole reply used to be re-parsed on every tick). Any edit that is not an append
 * re-parses the prefix. Known edge, as before: a reference-link definition does not reach
 * blocks drawn on their own.
 */
internal fun parseMarkdownRender(
    content: String,
    state: MarkdownStreamState = MarkdownStreamState(),
    parse: (String) -> ASTNode = ::parseMarkdownTree,
): MarkdownRender {
    val processed = preProcessMarkdownMapped(content)
    val text = processed.text
    val boundary = lastStableBoundary(text, beforeOpenFence = true).takeIf { it >= MARKDOWN_TAIL_PARSE_MIN_PREFIX } ?: 0
    val prefix = text.substring(0, boundary)
    if (prefix != state.prefix) {
        val pieces = if (state.prefix.isNotEmpty() && prefix.startsWith(state.prefix)) {
            state.pieces + piecesOf(prefix.substring(state.prefix.length), state.prefix.length, parse)
        } else {
            piecesOf(prefix, 0, parse)
        }
        state.prefix = prefix
        state.pieces = pieces
        state.prefixHasHtml = pieces.any { it.tree.containsHtmlIn(it.text) }
    }
    val tail = text.substring(boundary)
    val tailTree = parse(tail)
    val blocks = topLevelBlocks(tailTree.children, tail.length)
    val finishedTail = blocks.dropLast(1).map { block ->
        val own = tail.substring(block.start, block.end)
        MarkdownPiece(boundary + block.start, own, blockTree(own, parse))
    }
    val live = blocks.lastOrNull()?.let { LiveMarkdown(boundary + it.start, tail, it.nodes, contentStart = boundary) }
    return MarkdownRender(
        finished = state.pieces + finishedTail,
        live = live,
        hasHtml = state.prefixHasHtml || tailTree.containsHtmlIn(tail),
        offsets = processed.offsets,
    )
}
