package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.geometry.CornerRadius
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.text.style.LineBreak
import me.rerere.rikkahub.ui.theme.ReadingSpacing
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import androidx.compose.runtime.compositionLocalOf
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.ArrowExpand01
import androidx.compose.ui.semantics.Role
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.table.DataTable
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.utils.toDp
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.LeafASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser

private const val TAG = "Markdown"

private val flavour by lazy {
    GFMFlavourDescriptor(
        makeHttpsAutoLinks = true, useSafeLinks = true
    )
}

private val parser by lazy {
    MarkdownParser(flavour)
}

private val INLINE_LATEX_REGEX = Regex("\\\\\\((.+?)\\\\\\)")
private val BLOCK_LATEX_REGEX = Regex("\\\\\\[(.+?)\\\\\\]", RegexOption.DOT_MATCHES_ALL)
val THINKING_REGEX = Regex("<think>([\\s\\S]*?)(?:</think>|$)", RegexOption.DOT_MATCHES_ALL)
private val CODE_BLOCK_REGEX = Regex("```[\\s\\S]*?```|`[^`\n]*`", RegexOption.DOT_MATCHES_ALL)
private val BREAK_LINE_REGEX = Regex("(?i)<br\\s*/?>")
private val LATEX_BLOCK_LINE_BREAK_REGEX = Regex("""[ \t]*\r?\n[ \t]*""")

/** One replacement made by preprocessing: source [start, end) became [length] characters. */
internal class TextEdit(val start: Int, val end: Int, val length: Int)

/**
 * Maps an offset in a reply's own text to its place in the preprocessed text the parser reads
 * (`\(..\)` and `\[..\]` become `$..$` and `$$..$$`), so a reveal mark lands on the characters it
 * revealed. [passes] are the replacements of each pass, in order.
 */
internal class MarkdownOffsets(private val passes: List<List<TextEdit>>) {

    fun toProcessed(offset: Int): Int {
        var at = offset
        for (edits in passes) at = shift(at, edits)
        return at
    }

    private fun shift(at: Int, edits: List<TextEdit>): Int {
        var delta = 0
        for (edit in edits) {
            when {
                at >= edit.end -> delta += edit.length - (edit.end - edit.start)
                at > edit.start -> return edit.start + delta + minOf(at - edit.start, edit.length)
                else -> break
            }
        }
        return at + delta
    }

    companion object {
        val IDENTITY = MarkdownOffsets(emptyList())
    }
}

/** A reply's text as the parser reads it, and where its own offsets went. */
internal class PreProcessed(val text: String, val offsets: MarkdownOffsets)

// 预处理markdown内容
private fun preProcessMapped(content: String): PreProcessed {
    // 先找出所有代码块的位置
    val codeBlocks = mutableListOf<IntRange>()
    CODE_BLOCK_REGEX.findAll(content).forEach { match ->
        codeBlocks.add(match.range)
    }

    // 检查位置是否在代码块内
    fun isInCodeBlock(position: Int): Boolean {
        return codeBlocks.any { range -> position in range }
    }

    // 替换行内公式 \( ... \) 到 $ ... $，但跳过代码块内的内容
    val inlineEdits = ArrayList<TextEdit>()
    var result = INLINE_LATEX_REGEX.replace(content) { matchResult ->
        if (isInCodeBlock(matchResult.range.first)) {
            matchResult.value // 保持原样
        } else {
            ("$" + matchResult.groupValues[1] + "$").also {
                inlineEdits += TextEdit(matchResult.range.first, matchResult.range.last + 1, it.length)
            }
        }
    }

    // 替换块级公式 \[ ... \] 到 $$ ... $$，但跳过代码块内的内容
    val blockEdits = ArrayList<TextEdit>()
    result = BLOCK_LATEX_REGEX.replace(result) { matchResult ->
        if (isInCodeBlock(matchResult.range.first)) {
            matchResult.value // 保持原样
        } else {
            val formula = matchResult.groupValues[1]
                .trim()
                .replace(LATEX_BLOCK_LINE_BREAK_REGEX, " ")
            ("$$" + formula + "$$").also {
                blockEdits += TextEdit(matchResult.range.first, matchResult.range.last + 1, it.length)
            }
        }
    }

    val offsets = if (inlineEdits.isEmpty() && blockEdits.isEmpty()) MarkdownOffsets.IDENTITY else MarkdownOffsets(listOf(inlineEdits, blockEdits))
    return PreProcessed(result, offsets)
}

private fun preProcess(content: String): String = preProcessMapped(content).text

@Preview(showBackground = true)
@Composable
private fun MarkdownPreview() {
    MaterialTheme {
        CompositionLocalProvider(LocalSettings provides Settings()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                MarkdownBlock(
                    content = "Hi there!", modifier = Modifier.background(Color.Red)
                )
                MarkdownBlock(
                    content = """
                    ### 🌍 This is Markdown Test This Markdown Test
                    1. How many roads must a man walk down
                        * the slings and arrows of outrageous fortune, Or to take arms against a sea of troubles,
                        * by opposing end them.
                            * How many times must a man look up, Before he can see the sky?
                            * How many times $ f(x) = \sum_{n=0}^{\infty} \frac{f^{(n)}(a)}{n!}(x-a)^n$
                    2. How many times must a man look up, Before he can see the sky?

                    * [ ] Before they're allowed to be free? Yes, 'n' how many times can a man turn his head
                    * [x] Before they're allowed to be free? Yes, 'n' how many times can a man turn his head

                    4. For in that sleep of death what dreams may come [citation](1)

                    This is Markdown Test, This <br/> is Markdown Test.
                    ha<br/>ha

                    ***
                    This is Markdown Test, This is Markdown Test.

                    | Name | Age | Address | Email | Job | Homepage |
                    | ---- | --- | ------- | ----- | --- | -------- |
                    | John | 25  | New York | john@example.com | Software Engineer | john.com |
                    | Jane | 26  | London   | jane@example.com | Data Scientist | jane.com |

                    ## HTML Escaping
                    This is a &gt;  test
                """.trimIndent()
                )
            }
        }
    }
}

internal fun parseMarkdownTree(text: String): ASTNode = parser.buildMarkdownTreeFromString(text)

/** [text] from [start] to [end] read as one paragraph of inline Markdown (nodes keep their offsets in [text]). */
internal fun parseInlineMarkdown(text: String, start: Int, end: Int): ASTNode =
    parser.parseInline(MarkdownElementTypes.PARAGRAPH, text, start, end)

internal fun preProcessMarkdown(content: String): String = preProcess(content)

internal fun preProcessMarkdownMapped(content: String): PreProcessed = preProcessMapped(content)

/** Content longer than this is parsed off the main thread even on first composition. */
internal const val MARKDOWN_MAX_SYNC_CHARS = 4_000

/**
 * Recently shown parse results by content, LRU, bounded by total characters. A long reply that
 * scrolled away used to come back blank and pop in while it re-parsed; it now renders at once.
 */
internal class RecentParseCache<V : Any>(private val maxChars: Int) {
    private val map = LinkedHashMap<String, V>(16, 0.75f, true)
    private var chars = 0

    @Synchronized
    fun get(content: String): V? = map[content]

    @Synchronized
    fun put(content: String, value: V) {
        if (content.length > maxChars) return
        if (map.put(content, value) == null) chars += content.length
        val eldest = map.entries.iterator()
        while (chars > maxChars && eldest.hasNext()) {
            val entry = eldest.next()
            if (entry.key == content) continue
            chars -= entry.key.length
            eldest.remove()
        }
    }
}

private val markdownParseCache = RecentParseCache<ShownMarkdown>(maxChars = 1_000_000)

/**
 * Gets a finished reply ready before it is shown (call it off the main thread), so its first frame
 * is the finished one. Its parse goes into the parse cache: a reply longer than the sync limit used
 * to come in empty and grow. Its formulas are typeset into the formula caches, in the styles the
 * chat's formulas are drawn in ([LatexStyles]): typeset as it came in, a formula drew as its source
 * first and the row changed height a frame later.
 */
internal fun warmMarkdownParse(content: String) {
    val shown = markdownParseCache.get(content)
        ?: parseShown(content, null, false, MarkdownStreamState(), SettleMemo(), SystemClock.uptimeMillis())
            .also { result -> if (result.settled == null) markdownParseCache.put(content, result.withoutStream()) }
    val inline = ArrayList<String>()
    val display = ArrayList<String>()
    shown.blocks.fastForEach { block -> block.nodes.fastForEach { collectFormulas(it, block.content, inline, display) } }
    if (inline.isNotEmpty() || display.isNotEmpty()) warmFormulas(inline, display)
}

/** The formulas under [node] as the renderer reads them: inline ones and display (block) ones. */
private fun collectFormulas(node: ASTNode, content: String, inline: MutableList<String>, display: MutableList<String>) {
    when (node.type) {
        GFMElementTypes.INLINE_MATH -> inline += node.getTextInNode(content).toString()
        GFMElementTypes.BLOCK_MATH -> display += node.getTextInNode(content).toString()
        else -> node.children.fastForEach { collectFormulas(it, content, inline, display) }
    }
}

/** True when [content] draws in full on its first frame: short enough to parse there, or parsed before. */
internal fun markdownShowsAtOnce(content: String): Boolean =
    content.length <= MARKDOWN_MAX_SYNC_CHARS || markdownParseCache.get(content) != null

/** What a block last rendered, kept outside composition so onDispose can cache it. */
private class LastParse(var content: String? = null, var result: ShownMarkdown? = null)

/**
 * One top-level block as drawn: [nodes] read against [content], which begins at [contentStart]
 * of the preprocessed reply. Finished or still being written, a block is drawn from the same
 * place, keyed by [start].
 */
@Immutable
internal class ShownBlock(
    val start: Int,
    val content: String,
    val nodes: List<ASTNode>,
    val contentStart: Int,
    val live: Boolean,
    /** For the block still being written: the pieces of its HTML, parsed off the main thread ([liveHtmlParts]). */
    val liveHtml: Map<Int, List<HtmlPart>>? = null,
) {
    // The nodes follow from the text, so equal text draws the same (and an unchanged block is skipped).
    override fun equals(other: Any?): Boolean = other is ShownBlock && other.start == start && other.live == live &&
        other.contentStart == contentStart && other.content == content

    override fun hashCode(): Int = 31 * start + contentStart
}

/**
 * What a MarkdownBlock draws: its blocks in order (the finished ones and the one still being
 * written), with the reveal marks the parse was made from ([tail], offsets into a source of
 * [sourceLength] characters) and how the live block was settled. [htmlRuns] are the <details>
 * that hold several of its blocks; [htmlOpen], per block, the drawn tags left open before it (empty
 * when none ever are); [htmlTexts], the Markdown inside the HTML of a reply being written, parsed.
 */
@Immutable
internal class ShownMarkdown(
    val blocks: List<ShownBlock>,
    val htmlRuns: List<HtmlRun>,
    val htmlOpen: List<OpenHtml>,
    val offsets: MarkdownOffsets,
    val settled: Settled?,
    val tail: StreamTail?,
    val sourceLength: Int,
    /** When a held half-written structure is to show as written; null when nothing is held. */
    val releaseAtMs: Long?,
    val htmlTexts: Map<String, ShownMarkdown> = emptyMap(),
) {
    fun withoutStream(): ShownMarkdown =
        if (tail == null && releaseAtMs == null && htmlTexts.isEmpty()) this else ShownMarkdown(blocks, htmlRuns, htmlOpen, offsets, settled, null, sourceLength, null)

    companion object {
        val EMPTY = ShownMarkdown(emptyList(), emptyList(), emptyList(), MarkdownOffsets.IDENTITY, null, null, 0, null)
    }
}

/** The live block's held structure, kept from one parse to the next (they run one at a time). */
internal class SettleMemo {
    private var blockStart = -1
    private var held: HeldSince? = null

    fun heldFor(start: Int): HeldSince? = if (start == blockStart) held else null

    fun keep(start: Int, held: HeldSince?) {
        blockStart = start
        this.held = held
    }
}

private class ParseInput(val content: String, val tail: StreamTail?, val settle: Boolean, val tick: Int)

/**
 * Parses [content] for drawing, off the main thread. While a reply is revealed ([settle]), the
 * block still being written is settled first (A4): its half-written Markdown is closed or held
 * back, and it is parsed from that.
 */
internal fun parseShown(
    content: String,
    tail: StreamTail?,
    settle: Boolean,
    state: MarkdownStreamState,
    memo: SettleMemo,
    nowMs: Long,
): ShownMarkdown {
    val render = parseMarkdownRender(content, state)
    var live = render.live
    var settled: Settled? = null
    var releaseAt: Long? = null
    if (settle && live != null) {
        val ownStart = (live.start - live.contentStart).coerceIn(0, live.content.length)
        val own = live.content.substring(ownStart)
        val result = settleTail(own, nowMs, memo.heldFor(live.start))
        memo.keep(live.start, result.held)
        releaseAt = result.releaseAtMs
        if (result.text !== own) {
            settled = result
            live = LiveMarkdown(live.start, result.text, parseMarkdownTree(result.text).children, contentStart = live.start)
        }
    }
    val blocks = ArrayList<ShownBlock>(render.finished.size + 1)
    render.finished.fastForEach { piece ->
        blocks += ShownBlock(piece.start, piece.text, piece.tree.children, contentStart = piece.start, live = false)
    }
    live?.let { blocks += ShownBlock(it.start, it.content, it.nodes, contentStart = it.contentStart, live = true) }
    // A reply being revealed is being written: its last block may still close what it opened. What
    // its finished blocks hold is read once, not again on every tick (state.htmlScan).
    val runs = htmlRunsOf(blocks, settle, state.htmlScan)
    val open = htmlOpenBefore(blocks, settle, state.htmlScan)
    var texts: Map<String, ShownMarkdown> = emptyMap()
    if (settle && live != null) {
        // The HTML of the block being written, and the Markdown in it, are parsed here, off the main
        // thread: drawing it used to parse them in composition on every tick.
        val last = blocks.lastIndex
        val runHere = runs.lastOrNull()?.takeIf { it.to == last }
        val parts = if (runHere == null) liveHtmlParts(live.nodes, live.content) else null
        if (parts != null) blocks[last] = ShownBlock(live.start, live.content, live.nodes, contentStart = live.contentStart, live = true, liveHtml = parts)
        val wanted = LinkedHashSet<String>()
        parts?.values?.forEach { htmlMarkdownTexts(it, wanted) }
        runHere?.let { htmlMarkdownTexts(it.parts, wanted) }
        if (wanted.isNotEmpty()) {
            val before = state.htmlTexts
            texts = wanted.associateWith { text -> before[text] ?: parseCell(text) }
        }
    }
    state.htmlTexts = texts
    return ShownMarkdown(blocks, runs, open, render.offsets, settled, tail, content.length, releaseAt, texts)
}

/**
 * The fresh steps of [tail] (offsets in the reply's own text) that fall in [block], moved into
 * the block's own text: through the preprocessing ([offsets]) and, for the live block, its
 * settling. A finished block keeps them while they are fresh, so its last words finish fading
 * instead of popping (B1); the block still being written always gets one (it may draw the caret).
 */
internal fun blockStreamFor(block: ShownBlock, tail: StreamTail?, offsets: MarkdownOffsets, settled: Settled?): BlockStream? {
    val length = block.content.length
    if (tail == null || tail.marks.isEmpty()) return if (block.live) BlockStream(emptyList(), length, live = true) else null
    val settledHere = if (block.live) settled else null
    fun place(sourceOffset: Int): Int {
        val inBlock = offsets.toProcessed(sourceOffset) - block.contentStart
        return settledHere?.toShown(inBlock) ?: inBlock
    }
    val marks = tail.marks
    val end = place(tail.length)
    val kept = ArrayList<RevealMark>(marks.size)
    for (i in marks.indices) {
        val from = place(marks[i].start)
        val to = if (i + 1 < marks.size) place(marks[i + 1].start) else end
        if (to <= 0 || from >= length || to <= from) continue
        kept += RevealMark(from.coerceAtLeast(0), marks[i].atMs)
    }
    if (kept.isEmpty()) return if (block.live) BlockStream(emptyList(), length, live = true) else null
    return BlockStream(kept, end.coerceIn(0, length), block.live)
}

@Composable
fun MarkdownBlock(
    content: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    onClickCitation: (String) -> Unit = {}
) {
    val streamTail = LocalStreamTail.current
    val streamFx = LocalStreamFx.current
    // Half-written Markdown is settled only while a reply is being revealed.
    val settle = streamFx != null
    val settleMemo = remember { SettleMemo() }
    // Phase 10 R9f: the first parse used to run synchronously during composition. Long
    // documents now start from an empty AST and arrive via the background flow below;
    // short content still parses synchronously so the first frame is never blank.
    val lastParse = remember { LastParse() }
    var shown by remember {
        val cached = markdownParseCache.get(content)
        mutableStateOf(
            when {
                cached != null -> cached.also { lastParse.content = content; lastParse.result = it }
                content.length <= MARKDOWN_MAX_SYNC_CHARS ->
                    parseShown(content, streamTail, settle, MarkdownStreamState(), settleMemo, SystemClock.uptimeMillis())
                        .also { lastParse.content = content; lastParse.result = it }
                else -> ShownMarkdown.EMPTY
            }
        )
    }
    // The streaming reply's parsed prefix, kept across ticks (used only by the parse flow below).
    val streamState = remember { MarkdownStreamState() }
    // Cache only what was on screen when the block left it: streaming's many partial parses
    // would otherwise churn the cache. A settled (half-written) parse is not kept either.
    DisposableEffect(Unit) {
        onDispose {
            val shownContent = lastParse.content
            val result = lastParse.result
            if (shownContent != null && result != null && result.settled == null) {
                markdownParseCache.put(shownContent, result.withoutStream())
            }
        }
    }

    // 监听内容变化，重新解析AST树
    // 这里在后台线程解析AST树, 防止频繁更新的时候掉帧
    var settleTick by remember { mutableIntStateOf(0) }
    val updatedContent by rememberUpdatedState(content)
    val updatedTail by rememberUpdatedState(streamTail)
    val updatedSettle by rememberUpdatedState(settle)
    LaunchedEffect(Unit) {
        val scope = this
        var release: Job? = null
        // The reveal marks travel with the text they were made for (B2), so a drawn paragraph
        // is never faded against text that is not parsed yet.
        snapshotFlow { ParseInput(updatedContent, updatedTail, updatedSettle, settleTick) }
            .distinctUntilChanged { old, new -> old.content == new.content && old.settle == new.settle && old.tick == new.tick }
            // 2026-10-03 perf round - sample + map instead of mapLatest: a new token used to
            // CANCEL the in-flight parse, so long streaming replies restarted the parse on
            // every token and could never finish until the stream paused. map() runs parses
            // sequentially - never cancelled; snapshotFlow never completes, so the trailing
            // text still renders on the next tick.
            // conflate (not sample): the parse follows the paced text at once and skips only what
            // arrives mid-parse.
            .conflate()
            // A failed parse skips that text; the next one renders (a catch on the whole flow
            // used to end it, and the message stopped updating for good).
            .parsedEach(TAG) { input ->
                input.content to parseShown(input.content, input.tail, input.settle, streamState, settleMemo, SystemClock.uptimeMillis())
            }
            .flowOn(Dispatchers.Default)
            .collect { (parsed, result) ->
                lastParse.content = parsed
                lastParse.result = result
                shown = result
                // A held structure shows as written once its moment is up, even when nothing
                // else arrives (a pause, a slow model).
                release?.cancel()
                val releaseAt = result.releaseAtMs
                release = if (releaseAt == null) {
                    null
                } else {
                    scope.launch {
                        delay((releaseAt - SystemClock.uptimeMillis()).coerceAtLeast(0L) + 1L)
                        settleTick++
                    }
                }
            }
    }

    // One renderer for every reply (B6): HTML in it is drawn here too, so it keeps find-in-chat,
    // read-along, the reveal fade, the caret and settling.
    val current = shown
    // The marks a parse was made with are the ones drawn on it; a newer tail for the same
    // text (marks running out) replaces them, never one for text not parsed yet.
    val drawTail = when {
        streamTail == null -> null
        streamTail.length == current.sourceLength -> streamTail
        else -> current.tail
    }
    ShownMarkdownColumn(
        shown = current,
        modifier = modifier,
        style = style,
        onClickCitation = onClickCitation,
        streamOf = { block -> if (streamFx == null) null else blockStreamFor(block, drawTail, current.offsets, current.settled) },
    )
}

/** The blocks of [shown], parsed already, one under the other. */
@Composable
internal fun ShownMarkdownColumn(
    shown: ShownMarkdown,
    style: TextStyle,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit,
    streamOf: (ShownBlock) -> BlockStream?,
) {
    ProvideTextStyle(style) {
        CompositionLocalProvider(LocalHtmlTexts provides shown.htmlTexts) {
        Column(
            modifier = modifier
        ) {
            // One call site for every block, finished or still being written, keyed by where
            // it starts (B1): the block that finishes keeps its composition when the next one
            // starts - an expanded code block stays expanded, math is not typeset again, the
            // paragraph is not rebuilt. Finished blocks are drawn from their own text and parse
            // and are skipped while they stay the same.
            val blocks = shown.blocks
            val runs = shown.htmlRuns
            var index = 0
            var nextRun = 0
            while (index < blocks.size) {
                val block = blocks[index]
                // A <details> over several blocks is drawn from its first: the blocks inside it keep
                // their own keys, fade and caret. It is drawn from the same call site as a block of
                // its own, so it keeps its state (a tap, a loaded image) as it grows and closes.
                val run = runs.getOrNull(nextRun)?.takeIf { it.from == index }
                val last = run?.to ?: index
                key(block.start) {
                    ShownMarkdownBlock(
                        block = block,
                        stream = streamOf(block),
                        place = BlockPlace(previous = blocks.getOrNull(index - 1)?.leadType(), hasNext = last < blocks.lastIndex),
                        onClickCitation = onClickCitation,
                        openHtml = shown.htmlOpen.getOrNull(index) ?: OpenHtml.NONE,
                        run = run?.let { HtmlRunHere(it, HtmlRefs(blocks, streamOf, shown.htmlOpen)) },
                    )
                }
                if (run != null) nextRun++
                index = last + 1
            }
        }
        }
    }
}

/** A <details> run drawn from its first block ([htmlRunsOf]), with the reply's blocks it holds. */
internal class HtmlRunHere(val run: HtmlRun, val refs: HtmlRefs)

/** The run the top-level HTML block being drawn starts; null for any other block. */
private val LocalHtmlRun = compositionLocalOf<HtmlRunHere?> { null }

/** True inside the pieces of an HTML block ([HtmlParts]), whose paragraphs carry no stream of their own. */
internal val LocalInsideHtml = compositionLocalOf { false }

/** The pieces of the HTML of the block being drawn when it is being written, parsed off the main thread ([ShownBlock.liveHtml]). */
private val LocalLiveHtmlParts = compositionLocalOf<Map<Int, List<HtmlPart>>?> { null }

/** The Markdown inside the HTML of a reply being written, parsed off the main thread ([ShownMarkdown.htmlTexts]). */
internal val LocalHtmlTexts = compositionLocalOf<Map<String, ShownMarkdown>> { emptyMap() }

/**
 * A table cell's Markdown, parsed already by its table ([CellParseMemo]). Each cell used to be a
 * full [MarkdownBlock]: a parse in composition, its own parse coroutine and a second parse off
 * the main thread, per cell.
 */
@Composable
private fun ParsedCell(shown: ShownMarkdown, style: TextStyle) {
    ShownMarkdownColumn(shown = shown, modifier = Modifier, style = style, onClickCitation = {}, streamOf = { null })
}

/** A cell's Markdown parsed as a block of its own (cells carry no stream: A1). */
internal fun parseCell(text: String): ShownMarkdown =
    parseShown(text, null, false, MarkdownStreamState(), SettleMemo(), SystemClock.uptimeMillis())

/**
 * A table's cells, each parsed once and kept while it stays the same: a streaming table changes
 * only its last cell, and only that cell is parsed again.
 */
internal class CellParseMemo<T>(private val parse: (String) -> T) {
    private var parsed = HashMap<String, T>()

    /** How many cells were parsed so far. */
    var parses = 0
        private set

    /** Every text's parse, from what is kept where it can be; texts no longer shown are let go. */
    fun cells(texts: Collection<String>): Map<String, T> {
        val next = HashMap<String, T>(texts.size)
        for (text in texts) {
            if (text in next) continue
            next[text] = parsed[text] ?: parse(text).also { parses++ }
        }
        parsed = next
        return next
    }
}

/**
 * Where a top-level block sits in its reply. Each block is drawn from its own parse, whose tree
 * ends in blank lines, so its node cannot see the blocks around it: without this every finished
 * paragraph, list, quote, code block and table lost its gap below and every heading its room
 * above, and the reading rhythm ([ReadingSpacing]) only held for the block still being written.
 */
@Immutable
internal data class BlockPlace(
    /** The type of the block before this one, or null at the top of the reply. */
    val previous: IElementType?,
    /** Another block follows this one. */
    val hasNext: Boolean,
)

private val LocalBlockPlace = compositionLocalOf<BlockPlace?> { null }

/** The drawn tags the HTML above the block being drawn left open ([htmlOpenBefore]). */
private val LocalOpenHtml = compositionLocalOf { OpenHtml.NONE }

/** The start offsets of the structural tags of the paragraph drawn piece by piece ([structuralHtmlTags]). */
private val LocalStructuralTags = compositionLocalOf<Set<Int>> { emptySet() }

/** The block's first node that is not a blank line. */
internal fun ShownBlock.leadType(): IElementType? =
    nodes.firstOrNull { it.type != MarkdownTokenTypes.EOL && it.type != MarkdownTokenTypes.WHITE_SPACE }?.type

/** True when [this] is a top-level node of the block it is drawn from. */
private fun ASTNode.isTopLevel(): Boolean = parent?.type == MarkdownElementTypes.MARKDOWN_FILE

/** Whether a block follows [node]: its own tree first, then, for a top-level node, the reply. */
@Composable
private fun hasBlockAfter(node: ASTNode): Boolean =
    node.nextBlockSibling() != null || (node.isTopLevel() && LocalBlockPlace.current?.hasNext == true)

/** The type of the block before [node]: its own tree first, then, for a top-level node, the reply. */
@Composable
private fun blockBefore(node: ASTNode): IElementType? =
    node.prevBlockSibling()?.type ?: if (node.isTopLevel()) LocalBlockPlace.current?.previous else null

/** One block of a reply, with the fresh steps (and, for the block being written, the caret) inside it. */
@Composable
internal fun ShownMarkdownBlock(
    block: ShownBlock,
    stream: BlockStream?,
    place: BlockPlace,
    onClickCitation: (String) -> Unit,
    openHtml: OpenHtml = OpenHtml.NONE,
    run: HtmlRunHere? = null,
) {
    CompositionLocalProvider(
        LocalBlockStream provides stream,
        LocalBlockPlace provides place,
        LocalOpenHtml provides openHtml,
        LocalHtmlRun provides run,
        LocalLiveHtmlParts provides block.liveHtml,
    ) {
        block.nodes.fastForEach { child ->
            MarkdownNode(node = child, content = block.content, onClickCitation = onClickCitation)
        }
    }
}

object HeaderStyle {
    private const val LINE_HEIGHT_RATIO = 1.25f

    fun fromLevel(level: Int, fontSizeRatio: Float): TextStyle {
        val fontSize = when (level) {
            1 -> 24.sp
            2 -> 22.sp
            3 -> 20.sp
            4 -> 18.sp
            5 -> 16.sp
            else -> 14.sp
        } * fontSizeRatio

        return TextStyle(
            fontStyle = FontStyle.Normal,
            fontWeight = FontWeight.SemiBold,
            fontSize = fontSize,
            lineHeight = fontSize * LINE_HEIGHT_RATIO,
        )
    }

    fun verticalPadding(level: Int) = when (level) {
        1 -> 16.dp
        2 -> 14.dp
        3 -> 12.dp
        4 -> 10.dp
        5 -> 8.dp
        else -> 6.dp
    }

    fun fromMarkdownType(type: IElementType, fontSizeRatio: Float): TextStyle = fromLevel(
        level = when (type) {
            MarkdownElementTypes.ATX_1 -> 1
            MarkdownElementTypes.ATX_2 -> 2
            MarkdownElementTypes.ATX_3 -> 3
            MarkdownElementTypes.ATX_4 -> 4
            MarkdownElementTypes.ATX_5 -> 5
            MarkdownElementTypes.ATX_6 -> 6
            else -> 6
        },
        fontSizeRatio = fontSizeRatio,
    )

    fun verticalPadding(type: IElementType) = verticalPadding(
        level = when (type) {
            MarkdownElementTypes.ATX_1 -> 1
            MarkdownElementTypes.ATX_2 -> 2
            MarkdownElementTypes.ATX_3 -> 3
            MarkdownElementTypes.ATX_4 -> 4
            MarkdownElementTypes.ATX_5 -> 5
            else -> 6
        }
    )
}

@Composable
private fun MarkdownNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    listLevel: Int = 0
) {
    when (node.type) {
        // 文件根节点
        MarkdownElementTypes.MARKDOWN_FILE -> {
            node.children.fastForEach { child ->
                MarkdownNode(
                    node = child, content = content, modifier = modifier, onClickCitation = onClickCitation
                )
            }
        }

        // 段落
        MarkdownElementTypes.PARAGRAPH -> {
            Paragraph(
                node = node, content = content, modifier = modifier, onClickCitation = onClickCitation
            )
        }

        // 标题
        MarkdownElementTypes.ATX_1, MarkdownElementTypes.ATX_2, MarkdownElementTypes.ATX_3, MarkdownElementTypes.ATX_4, MarkdownElementTypes.ATX_5, MarkdownElementTypes.ATX_6 -> {
            val style = HeaderStyle.fromMarkdownType(
                type = node.type,
                fontSizeRatio = LocalSettings.current.displaySetting.fontSizeRatio,
            )
            // More room above a heading than below it, and none when it opens the reply. Under a
            // rule the rule's own 16dp is the room: the rule stays centred in its gap.
            val before = blockBefore(node)
            val headingTop = if (before != null && before != MarkdownTokenTypes.HORIZONTAL_RULE) {
                ReadingSpacing.headingExtraTop(headingLevel(node.type))
            } else {
                0.dp
            }
            ProvideTextStyle(value = LocalTextStyle.current.merge(style).copy(lineBreak = LineBreak.Heading)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    node.children.fastForEach { node ->
                        if (node.type == MarkdownTokenTypes.ATX_CONTENT) {
                            Paragraph(
                                node = node,
                                content = content,
                                onClickCitation = onClickCitation,
                                modifier = modifier.padding(top = headingTop, bottom = ReadingSpacing.headingBottom),
                                trim = true,
                            )
                        }
                    }
                }
            }
        }

        // 列表
        MarkdownElementTypes.UNORDERED_LIST -> {
            UnorderedListNode(
                node = node,
                content = content,
                modifier = modifier,
                onClickCitation = onClickCitation,
                level = listLevel
            )
        }

        MarkdownElementTypes.ORDERED_LIST -> {
            OrderedListNode(
                node = node,
                content = content,
                modifier = modifier,
                onClickCitation = onClickCitation,
                level = listLevel
            )
        }

        // Checkbox
        GFMTokenTypes.CHECK_BOX -> {
            val isChecked = node.getTextInNode(content).trim() == "[x]"
            Surface(
                shape = RoundedCornerShape(2.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                modifier = modifier,
            ) {
                Box(
                    modifier = Modifier
                        .padding(2.dp)
                        .size(LocalTextStyle.current.fontSize.toDp() * 0.8f),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isChecked) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // 引用块
        MarkdownElementTypes.BLOCK_QUOTE -> {
            // A quote is a thin rule and quieter text - no shaded block, no forced italics. The rule
            // is drawn in `outline`: outlineVariant was 1.4:1 on the page and all but vanished.
            val quoteGap = if (hasBlockAfter(node)) ReadingSpacing.block - 2.dp else 0.dp
            ProvideTextStyle(LocalTextStyle.current.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)) {
                val borderColor = MaterialTheme.colorScheme.outline
                Column(
                    modifier = Modifier
                        .enterWhileStreaming()
                        // The gap below sits outside the rule, so the rule ends with the quote.
                        .padding(bottom = quoteGap)
                        .drawWithContent {
                            drawContent()
                            drawRoundRect(
                                color = borderColor,
                                size = Size(3.dp.toPx(), size.height),
                                cornerRadius = CornerRadius(1.5.dp.toPx()),
                            )
                        }
                        .padding(start = 14.dp, top = 2.dp, bottom = 2.dp)) {
                    node.children.fastForEach { child ->
                        MarkdownNode(
                            node = child, content = content, onClickCitation = onClickCitation
                        )
                    }
                }
            }
        }

        // 链接
        MarkdownElementTypes.INLINE_LINK -> {
            val linkText = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)
                ?.findChildOfTypeRecursive(GFMTokenTypes.GFM_AUTOLINK, MarkdownTokenTypes.TEXT)?.getTextInNode(content)
                ?: ""
            val linkDest =
                node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getTextInNode(content) ?: ""
            // Through the app's safe handler: a raw ACTION_VIEW crashed on links no app opens.
            val uriHandler = LocalUriHandler.current
            Text(
                text = linkText,
                color = MaterialTheme.appSurfaces.onAccentContainer,
                textDecoration = TextDecoration.Underline,
                modifier = modifier.clickable { uriHandler.openUri(linkDest) })
        }

        // 加粗和斜体
        MarkdownElementTypes.EMPH -> {
            ProvideTextStyle(TextStyle(fontStyle = FontStyle.Italic)) {
                node.children.fastForEach { child ->
                    MarkdownNode(
                        node = child, content = content, modifier = modifier, onClickCitation = onClickCitation
                    )
                }
            }
        }

        MarkdownElementTypes.STRONG -> {
            ProvideTextStyle(TextStyle(fontWeight = FontWeight.SemiBold)) {
                node.children.fastForEach { child ->
                    MarkdownNode(
                        node = child, content = content, modifier = modifier, onClickCitation = onClickCitation
                    )
                }
            }
        }

        // GFM 特殊元素
        GFMElementTypes.STRIKETHROUGH -> {
            Text(
                text = node.getTextInNode(content), textDecoration = TextDecoration.LineThrough, modifier = modifier
            )
        }

        GFMElementTypes.TABLE -> {
            TableNode(node = node, content = content, modifier = modifier.enterWhileStreaming())
        }

        MarkdownTokenTypes.HORIZONTAL_RULE -> {
            // Centred in its gap: 16dp above (the block before already leaves its 14dp gap) and
            // 16dp below (a heading under a rule adds no room of its own). It used to be 30 / 16.
            HorizontalDivider(
                modifier = Modifier.padding(
                    top = ruleTopPadding(hasBlockBefore = blockBefore(node) != null),
                    bottom = if (hasBlockAfter(node)) RULE_GAP else 0.dp,
                ),
                color = MaterialTheme.colorScheme.outlineVariant,
                thickness = 0.5.dp
            )
        }

        // 图片
        MarkdownElementTypes.IMAGE -> {
            val altText = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)?.getTextInNode(content) ?: ""
            val imageUrl =
                node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getTextInNode(content) ?: ""
            Column(
                modifier = modifier.enterWhileStreaming(), horizontalAlignment = Alignment.CenterHorizontally
            ) {
                GatedMarkdownImage(url = imageUrl, contentDescription = altText)
            }
        }

        GFMElementTypes.INLINE_MATH -> {
            val formula = node.getTextInNode(content)
            val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
            if (enableLatexRendering) {
                MathInline(
                    formula, modifier = modifier.padding(horizontal = 1.dp),
                    fontSize = LocalTextStyle.current.fontSize
                )
            } else {
                Text(
                    text = formula,
                    fontFamily = JetbrainsMono,
                    modifier = modifier.padding(horizontal = 1.dp)
                )
            }
        }

        GFMElementTypes.BLOCK_MATH -> {
            val formula = node.getTextInNode(content)
            val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
            if (enableLatexRendering) {
                MathBlock(
                    formula, modifier = modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    fontSize = LocalTextStyle.current.fontSize
                )
            } else {
                Text(
                    text = formula,
                    fontFamily = JetbrainsMono,
                    modifier = modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                )
            }
        }

        MarkdownElementTypes.CODE_SPAN -> {
            val code = node.getTextInNode(content).trim('`')
            Text(
                text = code, fontFamily = JetbrainsMono, modifier = modifier
            )
        }

        MarkdownElementTypes.CODE_BLOCK -> {
            val code = node.getTextInNode(content)
            Text(
                text = code,
                modifier = modifier,
            )
        }

        // 代码块
        MarkdownElementTypes.CODE_FENCE -> {
            // 这里不能直接取CODE_FENCE_CONTENT的内容，因为首行indent没有包含在内
            // 因此，需要往上找到最后一个EOL元素，用它来作为代码块的起始offset
            val contentStartIndex = node.children.indexOfFirst { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }
            if (contentStartIndex == -1) return
            val eolElement =
                node.children.subList(0, contentStartIndex).findLast { it.type == MarkdownTokenTypes.EOL } ?: return
            val codeContentStartOffset = eolElement.endOffset
            val codeContentEndOffset =
                node.children.findLast { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }?.endOffset ?: return
            val code = content.substring(
                codeContentStartOffset, codeContentEndOffset
            ).trimIndent()

            val language =
                node.findChildOfTypeRecursive(MarkdownTokenTypes.FENCE_LANG)?.getTextInNode(content) ?: "plaintext"
            val hasEnd = node.findChildOfTypeRecursive(MarkdownTokenTypes.CODE_FENCE_END) != null

            HighlightCodeBlock(
                code = code,
                language = language,
                modifier = Modifier
                    .enterWhileStreaming()
                    .padding(bottom = if (hasBlockAfter(node)) ReadingSpacing.block else 0.dp)
                    .fillMaxWidth(),
                completeCodeBlock = hasEnd
            )
        }

        MarkdownTokenTypes.TEXT -> {
            val text = node.getTextInNode(content)
            Text(
                text = text,
                modifier = modifier,
            )
        }

        // HTML is drawn here (B6): <details>, <table>, <progress>, <img> and <hr> as blocks, layout
        // tags (<div>, <p>, <center>...) as what they hold, the text inside them as Markdown, every
        // other tag as the text it is.
        MarkdownElementTypes.HTML_BLOCK -> {
            HtmlBlockNode(node = node, content = content, modifier = modifier, onClickCitation = onClickCitation)
        }

        // A tag inside a paragraph drawn piece by piece (one with an image): an <img> or a
        // <progress> is drawn, a tag drawn as a style or as structure leaves nothing, any other
        // tag (a lone mention of <div> too) shows as text.
        MarkdownTokenTypes.HTML_TAG -> {
            val tag = node.getTextInNode(content)
            val widget = inlineHtmlWidget(tag)
            when {
                widget != null && widget.name == "img" -> HtmlImage(attrs = htmlAttributes(widget.attrs), modifier = modifier)
                widget != null && widget.name == "progress" -> HtmlProgress(attrs = htmlAttributes(widget.attrs), modifier = modifier)
                htmlTagShowsAsText(tag) -> Text(text = tag, modifier = modifier)
                isDrawnHtmlTag(tag) && node.startOffset !in LocalStructuralTags.current -> Text(text = tag, modifier = modifier)
            }
        }

        // 其他类型的节点，递归处理子节点
        else -> {
            // 递归处理其他节点的子节点
            node.children.fastForEach { child ->
                MarkdownNode(
                    node = child, content = content, modifier = modifier, onClickCitation = onClickCitation
                )
            }
        }
    }
}

/**
 * An HTML block. One that holds a tag drawn here is drawn as its pieces ([HtmlParts]); one that
 * holds none (`<String> is a type`, `<aside>`) reads as a paragraph, its tags shown as text. A
 * comment, or a layout tag with nothing in it, draws nothing.
 */
@Composable
private fun HtmlBlockNode(node: ASTNode, content: String, modifier: Modifier, onClickCitation: (String) -> Unit) {
    // A block still being written may close its tags later; a finished one has said all it will.
    val finished = LocalBlockStream.current?.live != true
    // A top-level block that opens a <details> running over the blocks after it draws them too.
    val run = LocalHtmlRun.current?.takeIf { node.isTopLevel() }
    // Its pieces: the run's (its own are not parsed too); while it is being written, the ones parsed
    // with the reply off the main thread; else parsed here, once.
    val parts = when {
        run != null -> run.run.parts
        else -> (if (finished) null else LocalLiveHtmlParts.current?.get(node.startOffset))
            ?: remember(content, node.startOffset, node.endOffset, finished) {
                parsedInComposition { htmlParts(htmlBlockText(node, content), finished) }
            }
    }
    val gap = if (hasBlockAfter(node)) ReadingSpacing.block else 0.dp
    when {
        parts.drawsNothing() -> Unit
        run == null && parts.none { it is HtmlElement } -> {
            // Read in place, so its words fade in, take the caret and light up for search and
            // read-along like any paragraph's. Inside a quote or a list, its own text is read
            // (without the quote's `>` or the item's indent on each line).
            val own = remember(content, node.startOffset, node.endOffset) { htmlBlockText(node, content) }
            val nested = own.length != node.endOffset - node.startOffset
            val paragraph = remember(content, node.startOffset, node.endOffset, nested) {
                if (nested) parseInlineMarkdown(own, 0, own.length) else parseInlineMarkdown(content, node.startOffset, node.endOffset)
            }
            if (nested) {
                // Its own text is not the block's: the block's reveal marks would land on the wrong
                // words, so it is drawn as finished text.
                CompositionLocalProvider(LocalBlockStream provides null) {
                    Paragraph(node = paragraph, content = own, onClickCitation = onClickCitation, modifier = modifier.padding(bottom = gap))
                }
            } else {
                Paragraph(node = paragraph, content = content, onClickCitation = onClickCitation, modifier = modifier.padding(bottom = gap))
            }
        }
        // Its pieces are parsed on their own: none carries the reply's fade or caret (the reply's
        // blocks a <details> holds keep theirs).
        else -> CompositionLocalProvider(LocalBlockStream provides null) {
            HtmlParts(
                parts = parts,
                onClickCitation = onClickCitation,
                refs = run?.refs,
                modifier = modifier
                    .enterWhileStreaming()
                    .padding(bottom = gap),
            )
        }
    }
}

@Composable
private fun UnorderedListNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    level: Int = 0
) {
    val bulletStyle = when (level % 3) {
        0 -> "• "
        1 -> "◦ "
        else -> "▪ "
    }

    Column(
        modifier = modifier.listBlockPadding(level, hasBlockAfter(node)),
        verticalArrangement = Arrangement.spacedBy(ReadingSpacing.listItem),
    ) {
        node.children.fastForEach { child ->
            if (child.type == MarkdownElementTypes.LIST_ITEM) {
                ListItemNode(
                    node = child,
                    content = content,
                    bulletText = bulletStyle,
                    ordered = false,
                    onClickCitation = onClickCitation,
                    level = level
                )
            }
        }
    }
}

@Composable
private fun OrderedListNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    level: Int = 0
) {
    Column(
        modifier = modifier.listBlockPadding(level, hasBlockAfter(node)),
        verticalArrangement = Arrangement.spacedBy(ReadingSpacing.listItem),
    ) {
        var index = 1
        node.children.fastForEach { child ->
            if (child.type == MarkdownElementTypes.LIST_ITEM) {
                val numberText =
                    child.findChildOfTypeRecursive(MarkdownTokenTypes.LIST_NUMBER)?.getTextInNode(content) ?: "$index. "
                ListItemNode(
                    node = child,
                    content = content,
                    bulletText = numberText,
                    ordered = true,
                    onClickCitation = onClickCitation,
                    level = level
                )
                index++
            }
        }
    }
}

@Composable
private fun ListItemNode(
    node: ASTNode,
    content: String,
    bulletText: String,
    ordered: Boolean,
    onClickCitation: (String) -> Unit = {},
    level: Int,
) {
    Column {
        // 分离列表项的直接内容和嵌套列表
        val (directContent, nestedLists) = separateContentAndLists(node)
        // directContent 渲染处理
        if (directContent.isNotEmpty()) {
            Row {
                // A fixed marker column: wrapped lines hang under the text, not the bullet. A
                // number is content (step 3 of 5), so it is drawn in the text's own ink with
                // tabular figures; only a bullet steps back.
                Text(
                    text = bulletText.trimEnd(),
                    modifier = Modifier
                        .alignByBaseline()
                        .widthIn(min = ReadingSpacing.listMarker),
                    color = listMarkerInk(
                        ordered = ordered,
                        ink = LocalContentColor.current,
                        muted = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    style = if (ordered) LocalTextStyle.current.copy(fontFeatureSettings = "tnum") else LocalTextStyle.current,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    directContent.fastForEach { contentChild ->
                        MarkdownNode(
                            node = contentChild,
                            content = content,
                            onClickCitation = onClickCitation,
                            listLevel = level,
                        )
                    }
                }
            }
        }
        // nestedLists 渲染处理
        nestedLists.fastForEach { nestedList ->
            MarkdownNode(
                node = nestedList, content = content, onClickCitation = onClickCitation, listLevel = level + 1 // 增加层级
            )
        }
    }
}

/** A list marker's colour: a number in the text's own ink, a bullet in the muted colour at 55%. */
internal fun listMarkerInk(ordered: Boolean, ink: Color, muted: Color): Color =
    if (ordered) ink else muted.copy(alpha = 0.55f)

/** Room above a rule: the block before it already leaves [ReadingSpacing.block], so the rule adds the rest of [RULE_GAP]. */
internal fun ruleTopPadding(hasBlockBefore: Boolean): Dp =
    if (hasBlockBefore) maxOf(RULE_GAP - ReadingSpacing.block, 0.dp) else 0.dp

/** The space on each side of a horizontal rule. */
internal val RULE_GAP = 16.dp

/**
 * True when every typeset formula of a paragraph ([heights], in sp) fits in its [lineHeight], so
 * the paragraph can keep the reading pitch. A line height that is not in sp never qualifies.
 */
internal fun formulasFitLine(heights: List<TextUnit>, lineHeight: TextUnit): Boolean {
    if (!lineHeight.isSp) return false
    return heights.all { it.isSp && it.value <= lineHeight.value }
}

/** The heights of a paragraph's typeset formulas (its citation chips are one em and always fit). */
private fun Map<String, InlineTextContent>.formulaHeights(): List<TextUnit> =
    entries.filterNot { it.key.startsWith("citation:") }.map { it.value.placeholder.height }

// 分离列表项的直接内容和嵌套列表
private fun separateContentAndLists(listItemNode: ASTNode): Pair<List<ASTNode>, List<ASTNode>> {
    val directContent = mutableListOf<ASTNode>()
    val nestedLists = mutableListOf<ASTNode>()
    listItemNode.children.fastForEach { child ->
        when (child.type) {
            MarkdownElementTypes.UNORDERED_LIST, MarkdownElementTypes.ORDERED_LIST -> {
                nestedLists.add(child)
            }

            else -> {
                directContent.add(child)
            }
        }
    }
    return directContent to nestedLists
}

@Composable
internal fun Paragraph(
    node: ASTNode,
    content: String,
    trim: Boolean = false,
    onClickCitation: (String) -> Unit = {},
    modifier: Modifier,
) {
    // dumpAst(node, content)
    val blockGap = if (hasBlockAfter(node)) ReadingSpacing.block else 0.dp
    val openHtml = LocalOpenHtml.current
    if (node.findChildOfTypeRecursive(MarkdownElementTypes.IMAGE, GFMElementTypes.BLOCK_MATH) != null || node.hasHtmlWidget(content)) {
        val structural = remember(node, openHtml) { structuralHtmlTags(node, content, HashMap(openHtml.counts)) }
        CompositionLocalProvider(LocalStructuralTags provides structural) {
            FlowRow(modifier = modifier.padding(bottom = blockGap)) {
                node.children.fastForEach { child ->
                    MarkdownNode(
                        node = child, content = content, onClickCitation = onClickCitation
                    )
                }
            }
        }
        return
    }

    val colorScheme = MaterialTheme.colorScheme
    val linkColor = MaterialTheme.appSurfaces.onAccentContainer
    // The paragraph's own source: its text is remembered by this, not by the node and the whole
    // block (B1), so an unchanged paragraph in a block still being written - or one that has just
    // finished - is not built again.
    val source = node.getTextInNode(content)
    val hasInlineMath = remember(source) {
        node.findChildOfTypeRecursive(GFMElementTypes.INLINE_MATH) != null
    }
    val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering

    val textStyle = LocalTextStyle.current
    val density = LocalDensity.current
    val latexColorArgb = LocalContentColor.current.toArgb()
    val streamFx = LocalStreamFx.current
    val blockStream = if (streamFx == null) null else LocalBlockStream.current
    // Typography follows the reply, not the fade clock (G13): `--` and `...` are set once it ends.
    val replyStreaming = LocalReplyStreaming.current
    // A formula not typeset yet is typeset off the main thread (G12), in history too: scrolling a
    // math-heavy chat used to typeset every formula of a reply on the frame it came in. One that
    // comes in after the paragraph first showed (or while a reply streams) fades in.
    var latexReady by remember { mutableIntStateOf(0) }
    val fadeLatexIn = replyStreaming || streamFx != null || latexReady > 0
    val caretColor = MaterialTheme.colorScheme.primary
    // Per-paragraph direction: an Arabic/Hebrew paragraph renders RTL, a Latin
    // one stays LTR, even within the same message. Derived from the first strong
    // directional character of the paragraph's plain text.
    val textDirection = remember(source) {
        resolveTextDirection(source)
    }
    // A lone <span>, <font> or <a> shows as written once its paragraph is finished (a mention); in
    // the paragraph still being written its partner may be coming. Only a paragraph that has one is
    // built again when it finishes.
    val hasAttributeTag = remember(source) { node.hasAttributeTag(content) }
    // Inside HTML a paragraph has no stream of its own: while the reply is written, it may be too.
    val stillWritten = blockStream?.live == true || (LocalInsideHtml.current && replyStreaming)
    val lonesAreText = !(hasAttributeTag && stillWritten)
    FlowRow(
        modifier = modifier.padding(bottom = blockGap)
    ) {
        // The text and its inline map (citation chips, inline math) are built together under
        // one key set. They used to be remembered separately - the map on `node`, the text on
        // `content` - so the background re-parse (new nodes, same content) handed the cached
        // text a fresh empty map and every chip drew the U+FFFD placeholder.
        val built = remember(
            source,
            trim,
            enableLatexRendering,
            latexColorArgb,
            replyStreaming,
            fadeLatexIn,
            latexReady,
            colorScheme,
            linkColor,
            density,
            textStyle,
            onClickCitation,
            openHtml,
            lonesAreText,
        ) {
            buildParagraph(
                node = node,
                content = content,
                trim = trim,
                colorScheme = colorScheme,
                linkColor = linkColor,
                density = density,
                style = textStyle,
                enableLatexRendering = enableLatexRendering,
                latexColorArgb = latexColorArgb,
                onClickCitation = onClickCitation,
                finished = !replyStreaming,
                fadeLatexIn = fadeLatexIn,
                openHtml = openHtml,
                lonesAreText = lonesAreText,
            )
        }
        if (built.pendingLatex.isNotEmpty()) {
            // Typeset the new formulas off the main thread, then build the paragraph again
            // (a cache hit now); their source shows, quiet, meanwhile.
            LaunchedEffect(built.pendingLatex) {
                withContext(Dispatchers.Default) {
                    built.pendingLatex.forEach { inlineLatexCache.get(it) }
                }
                latexReady++
            }
        }
        val inlineContents = built.inline
        // Fresh words of a streaming reply fade in, drawn per frame by streamFade below.
        val shownText = built.text
        // "Search this chat" draws its matches highlighted.
        val search = LocalChatSearch.current
        val searchedText = if (search == null) {
            shownText
        } else {
            remember(shownText, search) { highlightMatches(shownText, search.query, search.background, search.color) }
        }
        // Read-along: the sentence being read aloud is lit.
        val spoken = LocalSpokenText.current
        val spokenColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
        val readText = if (spoken == null) {
            searchedText
        } else {
            remember(searchedText, spoken, spokenColor) { highlightSpoken(searchedText, spoken, spokenColor) }
        }
        var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
        // Fresh words fade by when they were revealed, on exactly the characters they drew (B2).
        val fadeRanges = if (blockStream == null || blockStream.marks.isEmpty()) {
            emptyList()
        } else {
            remember(built, blockStream, node.startOffset, node.endOffset) {
                blockStream.rangesIn(built.sources, node.startOffset, node.endOffset, built.text.length)
            }
        }
        // One caret per reply: after the last word of the block still being written. Table cells
        // and finished blocks have none (A1).
        val showCaret = blockStream?.live == true && endsContent(content, node.endOffset)
        val fadeModifier = if (streamFx == null || (fadeRanges.isEmpty() && !showCaret)) {
            Modifier
        } else {
            Modifier.streamFade(
                fx = streamFx,
                ranges = fadeRanges,
                showCaret = showCaret,
                caretColor = caretColor,
                layout = { layout },
            )
        }
        val caretMark = if (showCaret) Modifier.semantics { this[StreamCaret] = true } else Modifier
        val inlineCodeColor = MaterialTheme.appSurfaces.raised
        val inlineCodeRanges = remember(readText) {
            readText.getStringAnnotations(INLINE_CODE_TAG, 0, readText.length).map { it.start until it.end }
        }
        Text(
            text = readText,
            modifier = fadeModifier.then(caretMark).then(
                if (inlineCodeRanges.isEmpty()) Modifier else Modifier.inlineCodeBackgrounds(inlineCodeRanges, inlineCodeColor) { layout }
            ),
            onTextLayout = { layout = it },
            inlineContent = inlineContents,
            softWrap = true,
            overflow = TextOverflow.Visible,
            style = LocalTextStyle.current.let { base ->
                // A paragraph with inline math keeps the reading pitch whenever its formulas fit
                // in a line (one `$x$` used to drop the pitch and tighten the whole paragraph
                // against its neighbours). Only a formula taller than a line (a fraction) still
                // needs the free line height: a fixed one would draw it over its neighbours.
                val keepPitch = !(hasInlineMath && enableLatexRendering) ||
                    formulasFitLine(inlineContents.formulaHeights(), base.lineHeight)
                base.copy(
                    lineHeight = if (keepPitch) base.lineHeight else TextUnit.Unspecified,
                    textDirection = textDirection,
                )
            }
        )
    }
}

@Composable
private fun TableNode(node: ASTNode, content: String, modifier: Modifier = Modifier) {
    // 提取表格的标题行和数据行
    val headerNode = node.children.find { it.type == GFMElementTypes.HEADER }
    val rowNodes = node.children.filter { it.type == GFMElementTypes.ROW }

    // 计算列数（从标题行获取）
    val columnCount = headerNode?.children?.count { it.type == GFMTokenTypes.CELL } ?: 0

    // 检查是否有足够的列来显示表格
    if (columnCount == 0) return

    // 提取表头单元格文本
    val headerCells =
        headerNode?.children?.filter { it.type == GFMTokenTypes.CELL }?.map { it.getTextInNode(content).trim() }
            ?: emptyList()

    // 提取所有行的数据
    val rows = rowNodes.map { rowNode ->
        rowNode.children.filter { it.type == GFMTokenTypes.CELL }.map { it.getTextInNode(content).trim() }
    }

    // The table's own text (for copy) travels to the full-screen view, with copy, CSV and sorting.
    val tableMarkdown = remember(node, content) { node.getTextInNode(content).trim() }
    ReplyTable(
        headerCells = List(columnCount) { columnIndex -> headerCells.getOrElse(columnIndex) { "" } },
        rows = rows,
        tableMarkdown = tableMarkdown,
        modifier = modifier.padding(top = 4.dp, bottom = if (hasBlockAfter(node)) ReadingSpacing.block else 4.dp),
    )
}

/**
 * A table in a reply, from its cells' Markdown ([headerCells] sets the columns): a GFM table, or an
 * HTML <table> ([HtmlParts]). [tableMarkdown] is what copying it gives.
 */
@Composable
internal fun ReplyTable(headerCells: List<String>, rows: List<List<String>>, tableMarkdown: String, modifier: Modifier = Modifier) {
    val columnCount = headerCells.size
    if (columnCount == 0) return

    // 创建表头composable列表
    val numericColumns = remember(rows, columnCount) {
        List(columnCount) { c -> isNumericColumn(rows.map { it.getOrNull(c).orEmpty() }) }
    }
    val cellStyle = tableCellStyle()
    // The header row is bold on the card itself, with the rule under it: no tinted band.
    val headerStyle = tableHeaderStyle(cellStyle)
    // One parse for the whole table, kept across its updates: only a new or changed cell is parsed.
    val cellParses = remember { CellParseMemo(::parseCell) }
    val headerTexts = List(columnCount) { columnIndex -> if (columnIndex < headerCells.size) headerCells[columnIndex] else "" }
    val rowTexts = rows.map { rowData -> List(columnCount) { columnIndex -> if (columnIndex < rowData.size) rowData[columnIndex] else "" } }
    val parsedCells = cellParses.cells(headerTexts + rowTexts.flatten())
    val headers = List(columnCount) { columnIndex ->
        @Composable {
            TableCellBox(rightAligned = numericColumns[columnIndex]) {
                ParsedCell(shown = parsedCells.getValue(headerTexts[columnIndex]), style = headerStyle)
            }
        }
    }

    // 创建行数据composable列表
    val rowComposables = rowTexts.map { rowData ->
        List(columnCount) { columnIndex ->
            @Composable {
                TableCellBox(rightAligned = numericColumns[columnIndex]) {
                    ParsedCell(shown = parsedCells.getValue(rowData[columnIndex]), style = cellStyle)
                }
            }
        }
    }

    var showViewer by remember { mutableStateOf(false) }
    val cardColor = MaterialTheme.appSurfaces.card
    val openLabel = stringResource(R.string.code_viewer_open)

    // No "Table" band: the header row sits bold on the card. The first column stays in place while
    // the rest scroll under it, the end fades while more columns wait, and the pinned ⤢ opens it full
    // screen, where a tap on a column sorts by it.
    DataTable(
        headers = headers,
        rows = rowComposables,
        modifier = modifier
            .clip(MaterialTheme.shapes.medium)
            .border(BorderStroke(1.dp, MaterialTheme.appSurfaces.cardBorder), MaterialTheme.shapes.medium)
            .background(cardColor),
        cellPadding = 0.dp,
        cellBorder = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        headerBackground = Color.Transparent,
        columnMinWidths = List(columnCount) { 72.dp },
        columnMaxWidths = List(columnCount) { 220.dp },
        outerBorder = null,
        shape = RectangleShape,
        horizontalRulesOnly = true,
        columnAlignments = tableColumnAlignments(numericColumns),
        edgeColor = cardColor,
        frozenFirstColumn = true,
        headerAction = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(onClickLabel = openLabel, role = Role.Button) { showViewer = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowExpand01,
                    contentDescription = openLabel,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        },
        headerActionWidth = 48.dp,
    )
    if (showViewer) {
        TableViewerSheet(
            headerCells = headerCells,
            rows = rows,
            numericColumns = numericColumns,
            tableMarkdown = tableMarkdown,
            onDismiss = { showViewer = false },
        )
    }
}

// 构建CSV内容，对包含逗号/引号/换行的字段进行转义
internal fun buildTableCsv(headerCells: List<String>, rows: List<List<String>>): String {
    fun escape(field: String): String {
        return if (field.any { it == ',' || it == '"' || it == '\n' }) {
            "\"${field.replace("\"", "\"\"")}\""
        } else {
            field
        }
    }
    return buildString {
        appendLine(headerCells.joinToString(",") { escape(it) })
        rows.forEach { row ->
            appendLine(row.joinToString(",") { escape(it) })
        }
    }
}

private fun AnnotatedString.Builder.appendMarkdownNodeContent(
    node: ASTNode,
    content: String,
    trim: Boolean = false,
    inlineContents: MutableMap<String, InlineTextContent>,
    colorScheme: ColorScheme,
    linkColor: Color,
    density: Density,
    style: TextStyle,
    enableLatexRendering: Boolean = true,
    latexColorArgb: Int = 0,
    onClickCitation: (String) -> Unit = {},
    /** Finished text (not streaming): ... and -- may become … and –. */
    finished: Boolean = true,
    /** Where each piece landed in the text, and formulas to typeset later (null: not recorded). */
    build: InlineBuild? = null,
) {
    // Where this node starts in the drawn text, to record where its source landed (B2).
    val drawnFrom = length
    when {
        node.type == MarkdownTokenTypes.BLOCK_QUOTE -> {}

        node.type == GFMTokenTypes.GFM_AUTOLINK -> {
            val link = node.getTextInNode(content)
            withLink(LinkAnnotation.Url(link)) {
                withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                    append(link)
                }
            }
            build?.record(node.startOffset, node.endOffset, drawnFrom, length)
        }

        // An HTML tag the inline tags did not take (MD1): <br> is a new line, a comment or a drawn
        // tag that is structure (`text</details>`, an inline <p>...</p>) leaves nothing, and any
        // other tag (List<String>, a<b and c>d, a lone "<div>" in prose) shows as written, without
        // typographic quotes.
        node.type == MarkdownTokenTypes.HTML_TAG -> {
            val tag = node.getTextInNode(content)
            when {
                BREAK_LINE_REGEX.matches(tag.trim()) -> append("\n")
                htmlTagShowsAsText(tag) -> append(tag)
                isDrawnHtmlTag(tag) && build?.structuralTags?.contains(node.startOffset) != true -> append(tag)
            }
            build?.record(node.startOffset, node.endOffset, drawnFrom, length)
        }

        node is LeafASTNode -> {
            val text = node.getTextInNode(content).let {
                if (trim) {
                    it.trim()
                } else {
                    it
                }.replace(BREAK_LINE_REGEX, "\n")
            }
            // Typeset quotes and dashes (code spans and fences never reach this branch).
            append(
                text = smartTypography(
                    text = text,
                    before = content.getOrNull(node.startOffset - 1),
                    after = content.getOrNull(node.endOffset),
                    lengthMayChange = finished,
                ),
            )
            build?.record(node.startOffset, node.endOffset, drawnFrom, length)
        }

        node.type == MarkdownElementTypes.EMPH -> {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendInlineChildren(node.children.trim(MarkdownTokenTypes.EMPH, 1), content, colorScheme, build?.html) {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        linkColor = linkColor,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation,
                        finished = finished,
                        build = build,
                    )
                }
            }
        }

        node.type == MarkdownElementTypes.STRONG -> {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                appendInlineChildren(node.children.trim(MarkdownTokenTypes.EMPH, 2), content, colorScheme, build?.html) {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        linkColor = linkColor,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation,
                        finished = finished,
                        build = build,
                    )
                }
            }
        }

        node.type == GFMElementTypes.STRIKETHROUGH -> {
            withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendInlineChildren(node.children.trim(GFMTokenTypes.TILDE, 2), content, colorScheme, build?.html) {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        linkColor = linkColor,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation,
                        finished = finished,
                        build = build,
                    )
                }
            }
        }

        node.type == MarkdownElementTypes.INLINE_LINK -> {
            val linkDest =
                node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getTextInNode(content) ?: ""
            val linkTextNode = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)
            val linkText = linkTextNode?.getTextInNode(content)
                ?.trim { it == '[' || it == ']' } ?: linkDest
            appendInlineLink(linkText, linkDest, inlineContents, linkColor, onClickCitation)
            // A link draws its text; its brackets and address draw nothing. A citation is one chip.
            if (linkTextNode != null && !linkText.startsWith("citation,")) {
                build?.record(linkTextNode.startOffset + 1, linkTextNode.endOffset - 1, drawnFrom, length)
            } else {
                build?.record(node.startOffset, node.endOffset, drawnFrom, length)
            }
        }

        node.type == MarkdownElementTypes.AUTOLINK -> {
            val links = node.children.trim(MarkdownTokenTypes.LT, 1).trim(MarkdownTokenTypes.GT, 1)
            links.fastForEach { link ->
                withLink(LinkAnnotation.Url(link.getTextInNode(content))) {
                    withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                        append(link.getTextInNode(content))
                    }
                }
            }
            build?.record(node.startOffset, node.endOffset, drawnFrom, length)
        }

        node.type == MarkdownElementTypes.CODE_SPAN -> {
            val code = node.getTextInNode(content).trim('`')
            pushStringAnnotation(INLINE_CODE_TAG, "")
            withStyle(
                SpanStyle(
                    fontFamily = JetbrainsMono,
                    fontSize = 0.9.em,
                    color = colorScheme.onSurface,
                )
            ) {
                append(THIN_SPACE)
                append(code)
                append(THIN_SPACE)
            }
            pop()
            build?.record(node.startOffset, node.endOffset, drawnFrom, length)
        }

        node.type == GFMElementTypes.INLINE_MATH -> {
            val formula = node.getTextInNode(content)
            if (enableLatexRendering) {
                val fontSizePx = with(density) { style.fontSize.toPx() }
                // 将过长的行内公式按顶层运算符水平拆分为多段，每段最大宽度限制为字号的两倍，
                // 使其能在文本流中换行，避免单体公式超出可用宽度被挤出屏幕
                val latexKey = LatexKey(formula, fontSizePx, latexColorArgb, maxWidthPx = fontSizePx * 2)
                LatexStyles.sawInline(fontSizePx, latexColorArgb)
                // Typeset once for the whole app (G12), never here: a formula not typeset yet is
                // typeset off the main thread and its source stands in, quiet.
                val drawables = inlineLatexCache.peek(latexKey)?.value
                if (drawables == null) {
                    build?.pendingLatex?.add(latexKey)
                    withStyle(
                        SpanStyle(
                            color = Color(latexColorArgb).let { it.copy(alpha = it.alpha * 0.5f) },
                            fontFamily = JetbrainsMono,
                            fontSize = 0.9.em,
                        )
                    ) {
                        append(formula)
                    }
                } else if (drawables.isEmpty()) {
                    // 拆分失败时回退为单体内联渲染
                    appendInlineContent(formula, "[Latex]")
                    val (width, height) = with(density) {
                        assumeLatexSize(
                            latex = formula, fontSize = fontSizePx
                        ).let {
                            it.width().toSp() to it.height().toSp()
                        }
                    }
                    inlineContents.putIfAbsent(/* key = */ formula,/* value = */ InlineTextContent(
                        placeholder = Placeholder(
                            width = width,
                            height = height,
                            placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
                        ), children = {
                            MathInline(
                                latex = formula, modifier = Modifier
                            )
                        })
                    )
                } else {
                    drawables.forEachIndexed { index, drawable ->
                        // 段间插入零宽空格，提供换行点
                        if (index > 0) append(ZERO_WIDTH_SPACE)
                        val key = "latex:${formula.hashCode()}:$index"
                        appendInlineContent(key, "[Latex]")
                        val (width, height) = with(density) {
                            drawable.bounds.width().toSp() to drawable.bounds.height().toSp()
                        }
                        inlineContents.putIfAbsent(
                            key, InlineTextContent(
                                placeholder = Placeholder(
                                    width = width,
                                    height = height,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
                                ), children = {
                                    FadingLatexDrawable(drawable = drawable, semanticsLabel = formula, fadeIn = build?.fadeLatexIn == true)
                                })
                        )
                    }
                }
            } else {
                // 禁用 LaTeX 渲染时，以等宽字体显示原始公式
                withStyle(
                    SpanStyle(
                        fontFamily = JetbrainsMono,
                        fontSize = 0.95.em,
                    )
                ) {
                    append(formula)
                }
            }
            build?.record(node.startOffset, node.endOffset, drawnFrom, length)
        }

        // 其他类型继续递归处理
        else -> {
            appendInlineChildren(node.children, content, colorScheme, build?.html) {
                appendMarkdownNodeContent(
                    node = it,
                    content = content,
                    inlineContents = inlineContents,
                    colorScheme = colorScheme,
                    linkColor = linkColor,
                    density = density,
                    style = style,
                    enableLatexRendering = enableLatexRendering,
                    latexColorArgb = latexColorArgb,
                    onClickCitation = onClickCitation,
                    finished = finished,
                    build = build,
                )
            }
        }
    }
}

/** A link, a citation chip or an @mention, as it draws inside a paragraph. */
private fun AnnotatedString.Builder.appendInlineLink(
    linkText: String,
    linkDest: String,
    inlineContents: MutableMap<String, InlineTextContent>,
    linkColor: Color,
    onClickCitation: (String) -> Unit,
) {
    if (linkText.startsWith("citation,")) {
        // 如果是引用，则特殊处理
        val domain = linkText.substringAfter("citation,")
        val id = linkDest
        if (id.isNotBlank()) {
            inlineContents.putIfAbsent(
                "citation:$linkDest", InlineTextContent(
                    placeholder = Placeholder(
                        width = citationChipWidth(domain),
                        height = 1.em,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                    ), children = {
                        CitationChip(domain = domain, onClick = { onClickCitation(id.trim()) })
                    })
            )
            appendInlineContent("citation:$linkDest")
        }
    } else if (linkDest.startsWith(me.rerere.rikkahub.room.RoomText.MENTION_SCHEME)) {
        // Rooms: an @mention in the agent's colour (not a web link).
        val ink = me.rerere.rikkahub.room.RoomText.mentionColour(linkDest)?.let { Color(it) } ?: linkColor
        withStyle(SpanStyle(color = ink, fontWeight = FontWeight.SemiBold)) {
            append(linkText)
        }
    } else {
        withLink(LinkAnnotation.Url(linkDest)) {
            withStyle(
                SpanStyle(
                    color = linkColor, textDecoration = TextDecoration.Underline
                )
            ) {
                append(linkText)
            }
        }
    }
}

/**
 * What a paragraph's build collects besides its text: where its source landed, and formulas to
 * typeset off the main thread. [structuralTags] are the start offsets of its drawn HTML tags that are
 * structure, not text.
 */
private class InlineBuild(val sources: SourceMap, val fadeLatexIn: Boolean, val structuralTags: Set<Int>, val html: InlineHtmlContext) {
    val pendingLatex = ArrayList<LatexKey>()

    fun record(srcStart: Int, srcEnd: Int, drawnStart: Int, drawnEnd: Int) = sources.add(srcStart, srcEnd, drawnStart, drawnEnd)
}

/** A paragraph's text, its inline pieces, where its source landed in it, and formulas still to typeset. */
private class BuiltParagraph(
    val text: AnnotatedString,
    val inline: Map<String, InlineTextContent>,
    val sources: SourceMap,
    val pendingLatex: List<LatexKey>,
)

/** How many times a paragraph's text has been built (tests check a finished paragraph is not rebuilt). */
internal var paragraphBuildCount = 0
    private set

private fun buildParagraph(
    node: ASTNode,
    content: String,
    trim: Boolean,
    colorScheme: ColorScheme,
    linkColor: Color,
    density: Density,
    style: TextStyle,
    enableLatexRendering: Boolean,
    latexColorArgb: Int,
    onClickCitation: (String) -> Unit,
    finished: Boolean,
    fadeLatexIn: Boolean,
    openHtml: OpenHtml,
    lonesAreText: Boolean,
): BuiltParagraph {
    paragraphBuildCount++
    val inline = mutableStateMapOf<String, InlineTextContent>()
    val structural = structuralHtmlTags(node, content, HashMap(openHtml.counts))
    val build = InlineBuild(SourceMap(base = node.startOffset), fadeLatexIn, structural, InlineHtmlContext(linkColor, lonesAreText))
    val text = buildAnnotatedString {
        appendInlineChildren(node.children, content, colorScheme, build.html) { child ->
            appendMarkdownNodeContent(
                node = child,
                content = content,
                inlineContents = inline,
                colorScheme = colorScheme,
                linkColor = linkColor,
                onClickCitation = onClickCitation,
                style = style,
                density = density,
                trim = trim,
                enableLatexRendering = enableLatexRendering,
                latexColorArgb = latexColorArgb,
                finished = finished,
                build = build,
            )
        }
    }
    return BuiltParagraph(text, inline, build.sources, build.pendingLatex.distinct())
}

private fun ASTNode.getTextInNode(text: String): String {
    return text.substring(startOffset, endOffset)
}

private fun ASTNode.nextSibling(): ASTNode? {
    val brother = this.parent?.children ?: return null
    for (i in brother.indices) {
        if (brother[i] == this) {
            if (i + 1 < brother.size) {
                return brother[i + 1]
            }
        }
    }
    return null
}

private fun ASTNode.findChildOfTypeRecursive(vararg types: IElementType): ASTNode? {
    if (this.type in types) return this
    for (child in children) {
        val result = child.findChildOfTypeRecursive(*types)
        if (result != null) return result
    }
    return null
}

/** True when a <span>, <font> or <a> tag is written inside [this] paragraph (not in its code). */
private fun ASTNode.hasAttributeTag(content: String): Boolean = when (type) {
    MarkdownElementTypes.CODE_SPAN -> false
    MarkdownTokenTypes.HTML_TAG -> htmlTagName(getTextInNode(content)).let { it == "span" || it == "font" || it == "a" }
    else -> children.any { it.hasAttributeTag(content) }
}

/** True when an <img> with a source or a <progress> with a value is written inside [this] paragraph (not in its code). */
private fun ASTNode.hasHtmlWidget(content: String): Boolean = when (type) {
    MarkdownElementTypes.CODE_SPAN -> false
    MarkdownTokenTypes.HTML_TAG -> inlineHtmlWidget(getTextInNode(content)) != null
    else -> children.any { it.hasHtmlWidget(content) }
}

private fun List<ASTNode>.trim(type: IElementType, size: Int): List<ASTNode> {
    if (this.isEmpty() || size <= 0) return this
    var start = 0
    var end = this.size
    // 从头裁剪
    var trimmed = 0
    while (start < end && trimmed < size && this[start].type == type) {
        start++
        trimmed++
    }
    // 从尾裁剪
    trimmed = 0
    while (end > start && trimmed < size && this[end - 1].type == type) {
        end--
        trimmed++
    }
    return this.subList(start, end)
}

/** A run of top-level nodes drawn together: one block and the blank lines after it. */
internal class MarkdownTopBlock(val start: Int, val end: Int, val nodes: List<ASTNode>)

/**
 * Splits a document's top-level nodes into blocks, each one block plus the blank lines after it,
 * covering [length] characters without gaps. Blank lines stay with the block before them, so a
 * paragraph still sees a next sibling and keeps its bottom spacing when drawn on its own.
 */
internal fun topLevelBlocks(children: List<ASTNode>, length: Int): List<MarkdownTopBlock> {
    val groups = mutableListOf<MutableList<ASTNode>>()
    children.forEach { child ->
        val blank = child.type == MarkdownTokenTypes.EOL || child.type == MarkdownTokenTypes.WHITE_SPACE
        if (blank && groups.isNotEmpty()) groups.last() += child else groups += mutableListOf(child)
    }
    return groups.mapIndexed { index, nodes ->
        val start = if (index == 0) 0 else nodes.first().startOffset
        val end = groups.getOrNull(index + 1)?.first()?.startOffset ?: length
        MarkdownTopBlock(start, end, nodes)
    }
}

/** A table's CSV as bytes, led by a UTF-8 byte order mark so spreadsheet apps read it as UTF-8. */
internal fun csvBytes(csv: String): ByteArray = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + csv.toByteArray(Charsets.UTF_8)

/** A table as HTML, so pasting it into a spreadsheet or document keeps the cells. */
internal fun buildTableHtml(headers: List<String>, rows: List<List<String>>): String = buildString {
    fun esc(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    append("<table>")
    append("<tr>")
    headers.forEach { append("<th>").append(esc(it)).append("</th>") }
    append("</tr>")
    rows.forEach { row ->
        append("<tr>")
        row.forEach { append("<td>").append(esc(it)).append("</td>") }
        append("</tr>")
    }
    append("</table>")
}

/**
 * The streaming reply's fresh words fading in and the soft caret after the last word, drawn
 * every frame from [StreamFx.clock] without rebuilding the text: an offscreen layer, the text,
 * then a DstOut mask over each fresh range. The ranges' outlines are made once per layout
 * (drawWithCache); each frame only their alpha changes (G14).
 */
private fun Modifier.streamFade(
    fx: StreamFx,
    ranges: List<FadeRange>,
    showCaret: Boolean,
    caretColor: Color,
    layout: () -> TextLayoutResult?,
): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val l = layout()
        val textLength = l?.layoutInput?.text?.length ?: 0
        val paths = if (l == null) {
            emptyList()
        } else {
            ranges.mapNotNull { range ->
                val from = range.from.coerceIn(0, textLength)
                val to = range.to.coerceIn(0, textLength)
                if (to <= from) null else l.getPathForRange(from, to) to range.atMs
            }
        }
        val cursor = if (showCaret && l != null) l.getCursorRect(textLength) else null
        val caretWidth = 2.dp.toPx()
        val caretHeight = 18.dp.toPx()
        val caretInset = 2.dp.toPx()
        onDrawWithContent {
            drawContent()
            val now = fx.clock.value
            paths.fastForEach { (path, atMs) ->
                val alpha = StreamTail.alphaForAge(now - atMs)
                if (alpha < 1f) {
                    drawPath(
                        path = path,
                        color = Color.Black.copy(alpha = 1f - alpha),
                        blendMode = BlendMode.DstOut,
                    )
                }
            }
            val strength = fx.caretStrength.value
            if (cursor != null && strength > 0f) {
                drawRoundRect(
                    color = caretColor.copy(alpha = caretAlpha(now) * strength),
                    topLeft = Offset(cursor.left + caretInset, cursor.center.y - caretHeight / 2f),
                    size = Size(caretWidth, caretHeight),
                    cornerRadius = CornerRadius(caretWidth / 2f),
                )
            }
        }
    }

/**
 * A block (code, table, quote, image) that first appears while the reply is streaming fades in
 * and rises 6dp instead of popping; in a finished or reopened reply it is simply there. Keyed on
 * the reply streaming, not on the fade clock (G13): the closing block of an old reply does not
 * fade and rise again each time it scrolls back into view.
 */
@Composable
private fun Modifier.enterWhileStreaming(): Modifier {
    val streaming = LocalReplyStreaming.current
    val progress = remember { androidx.compose.animation.core.Animatable(entranceStartAlpha(streaming)) }
    LaunchedEffect(Unit) {
        if (progress.value < 1f) progress.animateTo(1f, androidx.compose.animation.core.tween(220, easing = androidx.compose.animation.core.FastOutSlowInEasing))
    }
    return this.graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * 6.dp.toPx()
    }
}

private const val INLINE_CODE_TAG = "inline-code"

/** Pads inline code on both sides. */
private val THIN_SPACE = Char(0x2009)

/** A break point between the pieces of a split inline formula. */
private val ZERO_WIDTH_SPACE = Char(0x200B)

/** The next sibling that is a block, skipping line breaks and spaces between blocks. */
private fun ASTNode.nextBlockSibling(): ASTNode? {
    val siblings = parent?.children ?: return null
    val i = siblings.indexOf(this)
    if (i < 0) return null
    return siblings.drop(i + 1).firstOrNull { it.type != MarkdownTokenTypes.EOL && it.type != MarkdownTokenTypes.WHITE_SPACE }
}

/** The previous sibling that is a block, skipping line breaks and spaces. */
private fun ASTNode.prevBlockSibling(): ASTNode? {
    val siblings = parent?.children ?: return null
    val i = siblings.indexOf(this)
    if (i <= 0) return null
    return siblings.take(i).lastOrNull { it.type != MarkdownTokenTypes.EOL && it.type != MarkdownTokenTypes.WHITE_SPACE }
}

private fun headingLevel(type: IElementType): Int = when (type) {
    MarkdownElementTypes.ATX_1 -> 1
    MarkdownElementTypes.ATX_2 -> 2
    MarkdownElementTypes.ATX_3 -> 3
    MarkdownElementTypes.ATX_4 -> 4
    MarkdownElementTypes.ATX_5 -> 5
    else -> 6
}

/** A list's spacing: nested lists hang under the text, a top-level list keeps the block gap below. */
private fun Modifier.listBlockPadding(level: Int, hasBlockAfter: Boolean): Modifier = this
    .padding(start = if (level > 0) ReadingSpacing.listMarker else 0.dp)
    .padding(bottom = if (hasBlockAfter) ReadingSpacing.block else 0.dp)

/** Rounded backgrounds behind inline code, one per line it spans, drawn from the text layout. */
private fun Modifier.inlineCodeBackgrounds(
    ranges: List<IntRange>,
    color: Color,
    layout: () -> TextLayoutResult?,
): Modifier = drawBehind {
    val l = layout() ?: return@drawBehind
    val textLength = l.layoutInput.text.length
    val radius = CornerRadius(4.dp.toPx())
    val inset = 1.dp.toPx()
    ranges.forEach { range ->
        val start = range.first.coerceIn(0, textLength)
        val endExclusive = (range.last + 1).coerceIn(0, textLength)
        if (endExclusive <= start) return@forEach
        val firstLine = l.getLineForOffset(start)
        val lastLine = l.getLineForOffset(endExclusive - 1)
        for (line in firstLine..lastLine) {
            val from = if (line == firstLine) start else l.getLineStart(line)
            val to = if (line == lastLine) endExclusive else l.getLineEnd(line, visibleEnd = true)
            if (to <= from) continue
            val left = l.getHorizontalPosition(from, usePrimaryDirection = true)
            val right = l.getHorizontalPosition(to, usePrimaryDirection = true)
            drawRoundRect(
                color = color,
                topLeft = Offset(minOf(left, right), l.getLineTop(line) + inset),
                size = Size(kotlin.math.abs(right - left), l.getLineBottom(line) - l.getLineTop(line) - inset * 2),
                cornerRadius = radius,
            )
        }
    }
}

/** A column whose cells are all numbers (or blank) reads right-aligned, as in a spreadsheet. */
internal fun isNumericColumn(cells: List<String>): Boolean {
    val filled = cells.map { it.trim() }.filter { it.isNotEmpty() }
    if (filled.isEmpty()) return false
    return filled.all { NUMERIC_CELL.matches(it) }
}

private val NUMERIC_CELL = Regex("""^[-+−]?[$€£¥₼]?\s?\d[\d,. ]*\s?(%|[kKmMbB])?$""")

@Composable
internal fun tableCellStyle(): TextStyle = MaterialTheme.typography.bodyMedium.copy(
    fontSize = 14.sp,
    lineHeight = 20.sp,
    fontFeatureSettings = "tnum",
)

/** A table's header row: bold, in full ink, a touch smaller than the cells. */
@Composable
internal fun tableHeaderStyle(cellStyle: TextStyle): TextStyle = cellStyle.copy(
    fontWeight = FontWeight.SemiBold,
    fontSize = 13.sp,
    color = MaterialTheme.colorScheme.onSurface,
)

/** Where a table's columns sit in their cells: numbers at the end, as in a spreadsheet. */
internal fun tableColumnAlignments(numericColumns: List<Boolean>): List<Alignment> =
    numericColumns.map { if (it) Alignment.CenterEnd else Alignment.CenterStart }

/**
 * One cell's padding and stream isolation. A number column's end alignment comes from the table
 * ([tableColumnAlignments]): a cell that filled its width here measured as wide as the column cap
 * (220dp) while the table sized its columns, so every number column took the full cap.
 */
@Composable
internal fun TableCellBox(rightAligned: Boolean, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = if (rightAligned) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        // Each cell is drawn as a block of its own: it used to take the reply's caret and fresh-word
        // fade too, so every cell of a streaming table pulsed (A1, G5). The reply's one caret is drawn
        // after its last word.
        CompositionLocalProvider(
            LocalStreamTail provides null,
            LocalStreamFx provides null,
            LocalBlockStream provides null,
            content = content,
        )
    }
}
