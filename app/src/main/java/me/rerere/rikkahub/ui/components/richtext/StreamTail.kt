package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString

/** One reveal step of a streaming reply: the text from [start] on appeared at [atMs]. */
data class RevealMark(val start: Int, val atMs: Long)

/**
 * The fresh end of a streaming reply. Text revealed less than [FADE_MS] ago is drawn
 * dimmer by its age, so new words fade in; [length] is the revealed text's length.
 */
data class StreamTail(val marks: List<RevealMark>, val nowMs: Long, val length: Int) {

    fun alphaAt(offset: Int): Float {
        val mark = marks.lastOrNull { it.start <= offset } ?: return 1f
        return alphaForAge(nowMs - mark.atMs)
    }

    companion object {
        const val FADE_MS = 280L
        private const val START_ALPHA = 0.3f

        fun alphaForAge(ageMs: Long): Float =
            START_ALPHA + (1f - START_ALPHA) * (ageMs.toFloat() / FADE_MS).coerceIn(0f, 1f)
    }
}

/** Set only around the reply that is streaming right now. */
val LocalStreamTail = compositionLocalOf<StreamTail?> { null }

/**
 * Dims the fresh steps inside one rendered paragraph whose source ends [charsAfter]
 * characters before the end of the streamed text. Rendered text drops markup, so positions
 * are matched by distance from the end - close enough for a fade that lasts a quarter second.
 */
fun fadeTail(text: AnnotatedString, charsAfter: Int, tail: StreamTail, color: Color): AnnotatedString {
    val ranges = fadeRanges(text.length, charsAfter, tail)
    if (ranges.isEmpty()) return text
    return buildAnnotatedString {
        append(text)
        ranges.forEach { range ->
            val alpha = StreamTail.alphaForAge(tail.nowMs - range.atMs)
            if (alpha < 1f) {
                addStyle(SpanStyle(color = color.copy(alpha = color.alpha * alpha)), range.from, range.to)
            }
        }
    }
}

/** One fresh step inside a rendered paragraph: characters [from, to) appeared at [atMs]. */
data class FadeRange(val from: Int, val to: Int, val atMs: Long)

/**
 * The fresh steps that fall inside a rendered paragraph of [textLength] characters whose source
 * ends [charsAfter] characters before the end of the streamed text (matched by distance from
 * the end, as [fadeTail] does).
 */
fun fadeRanges(textLength: Int, charsAfter: Int, tail: StreamTail): List<FadeRange> {
    if (tail.marks.isEmpty()) return emptyList()
    val textEnd = tail.length - charsAfter
    if (textEnd <= tail.marks.first().start) return emptyList()
    val textStart = textEnd - textLength
    val out = ArrayList<FadeRange>(tail.marks.size)
    tail.marks.forEachIndexed { i, mark ->
        val end = tail.marks.getOrNull(i + 1)?.start ?: tail.length
        val from = (mark.start - textStart).coerceIn(0, textLength)
        val to = (end - textStart).coerceIn(0, textLength)
        if (to > from) out += FadeRange(from, to, mark.atMs)
    }
    return out
}

/** The soft caret breathes between 0.4 and full every 900ms while a reply is being written. */
fun caretAlpha(ms: Long): Float {
    val phase = (ms.mod(CARET_PERIOD_MS)).toFloat() / CARET_PERIOD_MS
    return 0.4f + 0.6f * (0.5f + 0.5f * kotlin.math.cos(2.0 * Math.PI * phase).toFloat())
}

const val CARET_PERIOD_MS = 900L

/** True when nothing but whitespace follows [from] in [content]: this paragraph ends the reply so far. */
fun endsContent(content: String, from: Int): Boolean {
    var i = content.length - 1
    while (i >= from && i >= 0) {
        if (!content[i].isWhitespace()) return false
        i--
    }
    return true
}

/**
 * What a streaming reply draws every frame: [clock] ticks on the frame clock while words fade
 * or the caret shows, [caretStrength] fades the caret out when the reply ends. Read only in
 * the draw phase, so nothing recomposes or re-parses per frame.
 */
@androidx.compose.runtime.Stable
class StreamFx(val clock: androidx.compose.runtime.State<Long>, val caretStrength: androidx.compose.runtime.State<Float>)

/** Set only around the reply that is streaming right now (with [LocalStreamTail]). */
val LocalStreamFx = compositionLocalOf<StreamFx?> { null }

/**
 * Where a paragraph's source landed in its drawn text. Each entry says the source range
 * [srcStart, srcEnd), counted from the paragraph's start ([base] in its block's text), was drawn
 * as [renStart, renEnd). Markup between entries (`**`, a link's address, an html tag) draws
 * nothing. Entries are added in source order.
 */
class SourceMap(private val base: Int = 0) {
    private var data = IntArray(32)
    private var count = 0

    fun add(srcStart: Int, srcEnd: Int, renStart: Int, renEnd: Int) {
        if (srcEnd <= srcStart) return
        if ((count + 1) * 4 > data.size) data = data.copyOf(data.size * 2)
        val at = count * 4
        data[at] = srcStart - base
        data[at + 1] = srcEnd - base
        data[at + 2] = renStart
        data[at + 3] = renEnd
        count++
    }

    /** Where source offset [src] (counted from the paragraph's start) is drawn; markup maps to the next drawn piece. */
    fun toRendered(src: Int, renderedLength: Int): Int {
        // The first entry whose source ends after src (entries are in source order).
        var lo = 0
        var hi = count
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (data[mid * 4 + 1] <= src) lo = mid + 1 else hi = mid
        }
        if (lo == count) return renderedLength
        val srcStart = data[lo * 4]
        val renStart = data[lo * 4 + 2]
        val renEnd = data[lo * 4 + 3]
        if (src <= srcStart) return renStart
        return (renStart + minOf(src - srcStart, renEnd - renStart)).coerceAtMost(renderedLength)
    }
}

/**
 * The fresh steps that fall inside one drawn block, in that block's own text: step i covers
 * [marks] i up to the next one's start, the last up to [end]. [live] is the block still being
 * written, the one that may draw the reply's caret.
 */
@Immutable
data class BlockStream(val marks: List<RevealMark>, val end: Int, val live: Boolean) {

    /**
     * The fresh steps inside one paragraph whose source is [nodeStart, nodeEnd) of the block's
     * text, in the paragraph's drawn offsets: mapped through [sources], not by distance from the
     * end, so markup (`**`, a link's address) and text not parsed yet never shift a fade (G7).
     */
    fun rangesIn(sources: SourceMap, nodeStart: Int, nodeEnd: Int, renderedLength: Int): List<FadeRange> {
        if (marks.isEmpty() || nodeEnd <= nodeStart) return emptyList()
        var out: ArrayList<FadeRange>? = null
        for (i in marks.indices) {
            val from = marks[i].start.coerceIn(nodeStart, nodeEnd)
            val to = (if (i + 1 < marks.size) marks[i + 1].start else end).coerceIn(nodeStart, nodeEnd)
            if (to <= from) continue
            val drawnFrom = sources.toRendered(from - nodeStart, renderedLength)
            val drawnTo = if (to >= nodeEnd) renderedLength else sources.toRendered(to - nodeStart, renderedLength)
            if (drawnTo <= drawnFrom) continue
            val ranges = out ?: ArrayList<FadeRange>(marks.size - i).also { out = it }
            ranges += FadeRange(drawnFrom, drawnTo, marks[i].atMs)
        }
        return out ?: emptyList()
    }
}

/** The fresh steps of the block being drawn; null outside a streaming reply and inside table cells. */
val LocalBlockStream = compositionLocalOf<BlockStream?> { null }

/** Set on the one paragraph that draws a streaming reply's caret (tests count it). */
val StreamCaret = SemanticsPropertyKey<Boolean>("StreamCaret")

/** A block that appears while its reply streams fades in from here; in a finished reply it is simply there. */
fun entranceStartAlpha(replyStreaming: Boolean): Float = if (replyStreaming) 0f else 1f
