package me.rerere.rikkahub.ui.components.richtext

import kotlin.math.abs

/*
 * Settling the block still being written (A4, G4), modelled on Vercel's `remend`: half-written
 * Markdown is not shown raw and then reflowed. Inline marks still open (`**`, `*`, `_`, `~~`,
 * `` ` ``) are closed for display, a marker with nothing after it yet is left out, a half-written
 * link shows as its text, a half-written image or citation not at all, and a half-written
 * structure - open math (`$`, `$$`, `\(`, `\[`), a table header with no delimiter row yet, a bare
 * list or heading marker, an HTML tag with no `>` yet - is held back for up to SETTLE_HOLD_MS (a
 * tag the renderer draws: TAG_HOLD_MS), then shown as written. Code spans and fences are left
 * alone. Once a construct closes, the text is shown exactly as written.
 */

/** How long a half-written structure may stay hidden before it shows as written. */
internal const val SETTLE_HOLD_MS = 500L

/**
 * How long a half-written tag the renderer draws (`<img src="https://exa`, `</summ`) may stay
 * hidden: it used to grow on screen as text until its `>` came. Prose that only looks like a tag
 * (`a<b then`) is held for [SETTLE_HOLD_MS] like any structure.
 */
internal const val TAG_HOLD_MS = 2_000L

/** A half-written structure hidden from offset [at] of the source since [sinceMs]. */
internal data class HeldSince(val at: Int, val sinceMs: Long)

/**
 * The block as shown: [text] is the source with ranges cut out (held, or markup of a half-written
 * link) and open inline marks closed. [held] is the structure being held (kept while it lasts,
 * even after it shows, so it is not held again); [releaseAtMs] is when it is to show as written,
 * null when nothing is hidden now.
 */
internal class Settled(
    val text: String,
    private val cutStarts: IntArray,
    private val cutEnds: IntArray,
    val held: HeldSince?,
    val releaseAtMs: Long?,
) {
    /** Where a source offset is in [text] (a cut-out offset lands where the cut was). */
    fun toShown(sourceOffset: Int): Int {
        var removed = 0
        for (k in cutStarts.indices) {
            val start = cutStarts[k]
            val end = cutEnds[k]
            when {
                sourceOffset >= end -> removed += end - start
                sourceOffset > start -> return start - removed
                else -> break
            }
        }
        return sourceOffset - removed
    }
}

/**
 * [source] (the block still being written) as it should show at [nowMs]. [previous] is the
 * last call's [Settled.held], so a structure is held for [SETTLE_HOLD_MS] in all, not per call.
 */
internal fun settleTail(source: String, nowMs: Long, previous: HeldSince? = null): Settled {
    if (source.isEmpty()) return Settled(source, NO_CUTS, NO_CUTS, null, null)
    // Code still being written streams as code.
    val fences = fencedRanges(source) ?: return Settled(source, NO_CUTS, NO_CUTS, null, null)
    val n = source.length

    val tagAt = halfWrittenTagStart(source, n, fences)
    var holdAt = -1
    for (candidate in intArrayOf(openMathStart(source, n, fences), tableHeaderStart(source, n, fences), markerOnlyLineStart(source, n, fences), tagAt)) {
        if (candidate >= 0 && (holdAt < 0 || candidate < holdAt)) holdAt = candidate
    }
    var held: HeldSince? = null
    var releaseAt: Long? = null
    var visibleEnd = n
    if (holdAt >= 0) {
        val since = if (previous != null && previous.at == holdAt) previous.sinceMs else nowMs
        val limit = if (holdAt == tagAt) tagHoldMs(source, tagAt) else SETTLE_HOLD_MS
        held = HeldSince(holdAt, since)
        if (nowMs - since < limit) {
            visibleEnd = holdAt
            releaseAt = since + limit
        }
    }

    val cuts = Cuts()
    if (visibleEnd < n) cuts.add(visibleEnd, n)
    val region = regionStart(source, visibleEnd, fences)
    linkCuts(source, region, visibleEnd, cuts)

    var (starts, ends) = cuts.normalized()
    var kept = applyCuts(source, starts, ends)
    val closing = closersFor(kept, minOf(region, kept.length))
    if (closing.danglingAt >= 0) {
        // A marker at the very end with nothing after it yet ("这是**", "and **") is left out.
        val from = toSource(closing.danglingAt, starts, ends)
        cuts.add(from, from + (kept.length - closing.danglingAt))
        val normalized = cuts.normalized()
        starts = normalized.first
        ends = normalized.second
        kept = kept.substring(0, closing.danglingAt)
    }
    if (starts.isEmpty() && closing.closers.isEmpty()) return Settled(source, NO_CUTS, NO_CUTS, held, releaseAt)
    return Settled(withClosers(kept, closing.closers), starts, ends, held, releaseAt)
}

private val NO_CUTS = IntArray(0)

private const val CITATION = "citation,"

/** Closers go before the trailing whitespace: `**word**` closes, `**word **` would not. */
private fun withClosers(text: String, closers: String): String {
    if (closers.isEmpty()) return text
    var body = text.length
    while (body > 0 && text[body - 1].isWhitespace()) body--
    return text.substring(0, body) + closers + text.substring(body)
}

/** Ranges left out of the shown text. */
private class Cuts {
    private val starts = ArrayList<Int>()
    private val ends = ArrayList<Int>()

    fun add(start: Int, end: Int) {
        if (end <= start) return
        starts += start
        ends += end
    }

    /** Sorted, overlaps merged. */
    fun normalized(): Pair<IntArray, IntArray> {
        if (starts.isEmpty()) return NO_CUTS to NO_CUTS
        val order = starts.indices.sortedBy { starts[it] }
        val outStarts = ArrayList<Int>(order.size)
        val outEnds = ArrayList<Int>(order.size)
        for (k in order) {
            if (outStarts.isNotEmpty() && starts[k] <= outEnds[outEnds.lastIndex]) {
                outEnds[outEnds.lastIndex] = maxOf(outEnds[outEnds.lastIndex], ends[k])
            } else {
                outStarts += starts[k]
                outEnds += ends[k]
            }
        }
        return outStarts.toIntArray() to outEnds.toIntArray()
    }
}

private fun applyCuts(text: String, starts: IntArray, ends: IntArray): String {
    if (starts.isEmpty()) return text
    val out = StringBuilder(text.length)
    var at = 0
    for (k in starts.indices) {
        out.append(text, at, starts[k])
        at = ends[k]
    }
    out.append(text, at, text.length)
    return out.toString()
}

/** The source offset of [keptOffset] in the text left after the sorted [starts]/[ends] cuts. */
private fun toSource(keptOffset: Int, starts: IntArray, ends: IntArray): Int {
    var pos = keptOffset
    for (k in starts.indices) {
        if (starts[k] <= pos) pos += ends[k] - starts[k] else break
    }
    return pos
}

/** Calls [action] with each line's [start, stop) in text[0, end); the last line may be empty. */
private inline fun forEachLine(text: String, end: Int, action: (start: Int, stop: Int) -> Unit) {
    var start = 0
    while (true) {
        val nl = text.indexOf('\n', start)
        val stop = if (nl < 0 || nl >= end) end else nl
        action(start, stop)
        if (stop >= end) return
        start = stop + 1
    }
}

private fun List<IntRange>.covers(pos: Int): IntRange? {
    for (range in this) if (pos in range) return range
    return null
}

private fun isBlank(text: String, start: Int, stop: Int): Boolean {
    for (i in start until stop) if (!text[i].isWhitespace()) return false
    return true
}

/** A blank line starts at [from]: only spaces up to a newline. */
private fun blankLineAt(text: String, from: Int, end: Int): Boolean {
    var k = from
    while (k < end && (text[k] == ' ' || text[k] == '\t')) k++
    return k < end && text[k] == '\n'
}

/** The fence a line opens or closes: its length, negative for `~~~`; 0 when it is not a fence line. */
private fun fenceRun(text: String, start: Int, stop: Int): Int {
    var i = start
    while (i < stop && text[i] == ' ' && i - start < 3) i++
    if (i >= stop) return 0
    val c = text[i]
    if (c != '`' && c != '~') return 0
    var j = i
    while (j < stop && text[j] == c) j++
    val n = j - i
    if (n < 3) return 0
    return if (c == '`') n else -n
}

/** The line is only a fence run (a closing fence carries no info string). */
private fun isBareFence(text: String, start: Int, stop: Int): Boolean {
    var i = start
    while (i < stop && text[i] == ' ') i++
    if (i >= stop) return false
    val c = text[i]
    while (i < stop && text[i] == c) i++
    return isBlank(text, i, stop)
}

/** Closed fenced code blocks, as ranges; null when the text ends inside an open one. */
private fun fencedRanges(text: String): List<IntRange>? {
    val ranges = ArrayList<IntRange>()
    var open = 0
    var openAt = 0
    forEachLine(text, text.length) { start, stop ->
        val run = fenceRun(text, start, stop)
        if (open == 0) {
            if (run != 0) {
                open = run
                openAt = start
            }
        } else if (run != 0 && (run > 0) == (open > 0) && abs(run) >= abs(open) && isBareFence(text, start, stop)) {
            ranges += openAt until stop
            open = 0
        }
    }
    return if (open != 0) null else ranges
}

/**
 * The end of the code span opened by the backticks at [at]: just after its closing run; past
 * the opening run when a paragraph break comes first (the backticks are literal); -1 when it is
 * still open at [end].
 */
private fun codeSpanEnd(text: String, at: Int, end: Int): Int {
    var n = 0
    while (at + n < end && text[at + n] == '`') n++
    var j = at + n
    while (j < end) {
        val c = text[j]
        if (c == '`') {
            var m = 0
            while (j + m < end && text[j + m] == '`') m++
            if (m == n) return j + m
            j += m
        } else {
            if (c == '\n' && blankLineAt(text, j + 1, end)) return at + n
            j++
        }
    }
    return -1
}

/** A `$` that opens inline math: `$x`, `$\alpha` - not a price (`$5`) or a lone sign (`$ `). */
private fun opensInlineMath(text: String, at: Int, end: Int): Boolean {
    if (at + 1 >= end) return false
    val next = text[at + 1]
    if (next.isWhitespace() || next.isDigit() || next == '$') return false
    if (at == 0) return true
    return !text[at - 1].isLetterOrDigit()
}

private const val MATH_NONE = 0
private const val MATH_DISPLAY = 1
private const val MATH_BRACKET = 2
private const val MATH_PAREN = 3
private const val MATH_INLINE = 4

/** Where math still open at the end of text[0, end) starts (`$$`, `\[`, `\(` or an opening `$`); -1 when none is. */
private fun openMathStart(text: String, end: Int, fences: List<IntRange>): Int {
    var i = 0
    var kind = MATH_NONE
    var openAt = -1
    while (i < end) {
        if (kind == MATH_NONE) {
            val fence = fences.covers(i)
            if (fence != null) {
                i = fence.last + 1
                continue
            }
        }
        val c = text[i]
        val next = if (i + 1 < end) text[i + 1] else ' '
        when (kind) {
            MATH_NONE -> when {
                c == '\\' && next == '(' -> {
                    kind = MATH_PAREN
                    openAt = i
                    i += 2
                }
                c == '\\' && next == '[' -> {
                    kind = MATH_BRACKET
                    openAt = i
                    i += 2
                }
                c == '\\' -> i += 2
                c == '`' -> {
                    val after = codeSpanEnd(text, i, end)
                    // An open code span: the rest is code.
                    if (after < 0) return -1
                    i = after
                }
                c == '$' && next == '$' -> {
                    kind = MATH_DISPLAY
                    openAt = i
                    i += 2
                }
                c == '$' && opensInlineMath(text, i, end) -> {
                    kind = MATH_INLINE
                    openAt = i
                    i++
                }
                else -> i++
            }
            MATH_DISPLAY -> if (c == '$' && next == '$') {
                kind = MATH_NONE
                i += 2
            } else {
                i++
            }
            MATH_BRACKET -> if (c == '\\' && next == ']') {
                kind = MATH_NONE
                i += 2
            } else {
                i++
            }
            MATH_PAREN -> if (c == '\\' && next == ')') {
                kind = MATH_NONE
                i += 2
            } else {
                i++
            }
            else -> when {
                c == '\\' -> i += 2
                c == '$' && !text[i - 1].isWhitespace() -> {
                    kind = MATH_NONE
                    i++
                }
                // Inline math ends with its paragraph: that `$` was not math.
                c == '\n' && blankLineAt(text, i + 1, end) -> {
                    kind = MATH_NONE
                    i++
                }
                else -> i++
            }
        }
    }
    return if (kind != MATH_NONE) openAt else -1
}

private fun isPipeLine(text: String, start: Int, stop: Int): Boolean {
    var i = start
    while (i < stop && text[i] == ' ') i++
    return i < stop && text[i] == '|'
}

private fun isDelimiterRow(text: String, start: Int, stop: Int): Boolean {
    var dash = false
    var pipe = false
    for (i in start until stop) {
        when (text[i]) {
            '-' -> dash = true
            '|' -> pipe = true
            ':', ' ', '\t' -> Unit
            else -> return false
        }
    }
    return dash && pipe
}

private fun pipes(text: String, start: Int, stop: Int): Int {
    var count = 0
    for (i in start until stop) if (text[i] == '|') count++
    return count
}

/** Where a table header that has no (complete) delimiter row yet starts; -1 when there is none at the end. */
private fun tableHeaderStart(text: String, end: Int, fences: List<IntRange>): Int {
    val starts = ArrayList<Int>()
    val stops = ArrayList<Int>()
    forEachLine(text, end) { start, stop ->
        starts += start
        stops += stop
    }
    var last = starts.lastIndex
    val endsWithNewline = last > 0 && starts[last] == stops[last]
    if (endsWithNewline) last--
    if (!isPipeLine(text, starts[last], stops[last])) return -1
    var first = last
    while (first > 0 && isPipeLine(text, starts[first - 1], stops[first - 1])) first--
    if (fences.covers(starts[first]) != null) return -1
    val count = last - first + 1
    // A header with no delimiter row yet.
    if (count == 1) return starts[first]
    // Two lines of bars that are no table: plain text.
    if (!isDelimiterRow(text, starts[first + 1], stops[first + 1])) return -1
    // The delimiter row still arriving (fewer cells than the header so far).
    if (count == 2 && !endsWithNewline &&
        pipes(text, starts[first + 1], stops[first + 1]) < pipes(text, starts[first], stops[first])
    ) {
        return starts[first]
    }
    return -1
}

/**
 * A tag still being written at the very end, as far as it has come: `<`, `</summ`,
 * `<img src="https://exa`, `<span style="color:` or a comment with no `-->` yet. The attribute
 * count is capped so a giant tag cannot run the regex engine out of stack.
 */
private val HALF_WRITTEN_TAG = Regex(
    """<(?:/?[A-Za-z][A-Za-z0-9-]*(?:\s+[A-Za-z:_][A-Za-z0-9_.:-]*(?:\s*=\s*(?:"[^"]*"?|'[^']*'?|[^\s"'=<>`]*)?)?){0,64}\s*/?|/|!(?:-(?:-[\s\S]*)?)?)?"""
)

/**
 * Where a tag still being written at the end of text[0, end) starts (outside code); -1 when none is.
 * A whole tag is passed over as one: what its attributes hold (a backtick, a quote, a `<`) is not
 * prose, and read as prose it opened a code span that hid the half-written tag after it, or made a
 * `<` inside a value the tag's start. A tag still being written runs to the end, whatever its
 * attributes hold so far.
 */
private fun halfWrittenTagStart(text: String, end: Int, fences: List<IntRange>): Int {
    var i = 0
    while (i < end) {
        val fence = fences.covers(i)
        if (fence != null) {
            i = fence.last + 1
            continue
        }
        when (text[i]) {
            '\\' -> i += 2
            '`' -> {
                val after = codeSpanEnd(text, i, end)
                // An open code span: the rest is code.
                if (after < 0) return -1
                i = after
            }
            '<' -> {
                val tagEnd = htmlTokenEndAt(text, i)
                if (tagEnd in (i + 1)..end) {
                    i = tagEnd
                    continue
                }
                if (mayBeHalfWrittenTag(text, i, end) && HALF_WRITTEN_TAG.toPattern().matcher(text).region(i, end).matches()) return i
                i++
            }
            else -> i++
        }
    }
    return -1
}

/** A tag still being written is no longer than this; past it, it shows as written. */
private const val HALF_WRITTEN_TAG_CAP = 1_024

/**
 * True when text[at, end) may be one tag still being written: not over [HALF_WRITTEN_TAG_CAP], with
 * no other `<` or `>` and no blank line in it (a tag may run over several lines, `<img\n  src=...`).
 * A malformed tag (`<a href="https://example.com>docs</a>`, its quote never closed) otherwise matched to
 * the end and held the rest of the reply for TAG_HOLD_MS. A comment may hold anything until its `-->`.
 */
private fun mayBeHalfWrittenTag(text: String, at: Int, end: Int): Boolean {
    if (text.startsWith("<!", at)) return true
    if (end - at > HALF_WRITTEN_TAG_CAP) return false
    var newline = false
    for (k in at + 1 until end) {
        when (text[k]) {
            '<', '>' -> return false
            '\n' -> {
                if (newline) return false
                newline = true
            }
            ' ', '\t', '\r' -> Unit
            else -> newline = false
        }
    }
    return true
}

/** How long the tag starting at [at] may be held: longer for a comment or a tag the renderer draws. */
private fun tagHoldMs(text: String, at: Int): Long {
    if (text.startsWith("<!", at)) return TAG_HOLD_MS
    var i = at + 1
    if (i < text.length && text[i] == '/') i++
    val start = i
    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '-')) i++
    if (i == start) return if (start > at + 1) TAG_HOLD_MS else SETTLE_HOLD_MS
    return if (isKnownHtmlTagName(text.substring(start, i).lowercase())) TAG_HOLD_MS else SETTLE_HOLD_MS
}

/** Where the last line starts when it is only a list, heading or quote marker ("- ", "1.", "##", ">"); -1 otherwise. */
private fun markerOnlyLineStart(text: String, end: Int, fences: List<IntRange>): Int {
    val start = if (end == 0) 0 else text.lastIndexOf('\n', end - 1) + 1
    if (start >= end || fences.covers(start) != null) return -1
    var i = start
    var quoted = false
    while (i < end && (text[i] == ' ' || text[i] == '>')) {
        if (text[i] == '>') quoted = true
        i++
    }
    var j = end
    while (j > i && text[j - 1].isWhitespace()) j--
    if (i >= j) return if (quoted) start else -1
    val length = j - i
    val c = text[i]
    val marker = when {
        length == 1 && (c == '-' || c == '*' || c == '+') -> true
        c == '#' -> length <= 6 && (i until j).all { text[it] == '#' }
        c.isDigit() -> length in 2..10 && (i until j - 1).all { text[it].isDigit() } && (text[j - 1] == '.' || text[j - 1] == ')')
        else -> false
    }
    return if (marker) start else -1
}

/** A line that begins a block of its own: list item, heading, quote or table row. */
private fun startsBlock(text: String, start: Int, stop: Int): Boolean {
    var i = start
    while (i < stop && text[i] == ' ') i++
    if (i >= stop) return false
    val c = text[i]
    val next = if (i + 1 < stop) text[i + 1] else ' '
    return when {
        c == '>' || c == '|' || c == '#' -> true
        (c == '-' || c == '*' || c == '+') && next == ' ' -> true
        c.isDigit() -> {
            var k = i
            while (k < stop && text[k].isDigit()) k++
            k < stop && (text[k] == '.' || text[k] == ')') && (k + 1 >= stop || text[k + 1] == ' ')
        }
        else -> false
    }
}

/** Where the paragraph, list item, heading or quote line being written starts: inline marks do not cross it. */
private fun regionStart(text: String, end: Int, fences: List<IntRange>): Int {
    var region = 0
    var prevBlank = true
    forEachLine(text, end) { start, stop ->
        if (fences.covers(start) != null) {
            prevBlank = true
            region = minOf(stop + 1, end)
            return@forEachLine
        }
        val blank = isBlank(text, start, stop)
        if (!blank && (prevBlank || startsBlock(text, start, stop))) region = start
        prevBlank = blank
    }
    return region
}

/** The `)` closing a link destination that starts at [from]: its index; -1 when still open at [end]; -2 when this is no link. */
private fun destinationEnd(text: String, from: Int, end: Int): Int {
    var depth = 1
    var i = from
    while (i < end) {
        when (text[i]) {
            '\\' -> i++
            '(' -> depth++
            ')' -> {
                depth--
                if (depth == 0) return i
            }
            '\n' -> return -2
        }
        i++
    }
    return -1
}

/** `[text](partial` shows as `text`; a half-written image or citation not at all. */
private fun partialLink(text: String, open: Int, close: Int, end: Int, cuts: Cuts) {
    when {
        open > 0 && text[open - 1] == '!' -> cuts.add(open - 1, end)
        text.startsWith(CITATION, open + 1) -> cuts.add(open, end)
        else -> {
            cuts.add(open, open + 1)
            cuts.add(close, end)
        }
    }
}

/** Cuts for a half-written link, image or citation in text[from, end). */
private fun linkCuts(text: String, from: Int, end: Int, cuts: Cuts) {
    // Table cells settle on their own.
    if (from >= end || isPipeLine(text, from, end)) return
    val opens = ArrayList<Int>()
    var i = from
    while (i < end) {
        val c = text[i]
        when {
            c == '\\' -> i += 2
            c == '`' -> {
                val after = codeSpanEnd(text, i, end)
                if (after < 0) break
                i = after
            }
            c == '[' -> {
                opens += i
                i++
            }
            c == ']' && opens.isNotEmpty() -> {
                val open = opens.removeAt(opens.lastIndex)
                if (i + 1 < end && text[i + 1] == '(') {
                    val close = destinationEnd(text, i + 2, end)
                    if (close == -1) {
                        partialLink(text, open, i, end, cuts)
                        return
                    }
                    i = if (close >= 0) close + 1 else i + 1
                } else {
                    i++
                }
            }
            else -> i++
        }
    }
    // A link text still being written: "[the do".
    for (open in opens) {
        if (open > 0 && text[open - 1] == '!') {
            cuts.add(open - 1, end)
            return
        }
        // "x[i" is an index, not a link.
        if (open > 0 && text[open - 1].isLetterOrDigit()) continue
        val label = text.substring(open + 1, end)
        if (label.startsWith(CITATION) || CITATION.startsWith(label)) cuts.add(open, end) else cuts.add(open, open + 1)
        return
    }
}

/** Past a line's indentation, quote markers, and list or heading marker. */
private fun skipLineMarkers(text: String, at: Int, end: Int): Int {
    var i = at
    while (i < end && (text[i] == ' ' || text[i] == '\t' || text[i] == '>')) i++
    if (i >= end) return i
    val c = text[i]
    if ((c == '-' || c == '*' || c == '+') && i + 1 < end && text[i + 1] == ' ') return i + 2
    if (c == '#') {
        var k = i
        while (k < end && text[k] == '#') k++
        return if (k < end && text[k] == ' ') k + 1 else i
    }
    if (c.isDigit()) {
        var k = i
        while (k < end && text[k].isDigit()) k++
        if (k + 1 < end && (text[k] == '.' || text[k] == ')') && text[k + 1] == ' ') return k + 2
    }
    return i
}

private fun Char.isAsciiLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

/** After a closed `$..$` or `$$..$$` at [at]; -1 when it is still open; [at] + 1 when this `$` opens no math. */
private fun mathSpanEnd(text: String, at: Int, end: Int): Int {
    if (at + 1 < end && text[at + 1] == '$') {
        var k = at + 2
        while (k + 1 < end) {
            if (text[k] == '$' && text[k + 1] == '$') return k + 2
            k++
        }
        return -1
    }
    if (!opensInlineMath(text, at, end)) return at + 1
    var k = at + 1
    while (k < end) {
        val c = text[k]
        when {
            c == '\\' -> k += 2
            c == '$' && !text[k - 1].isWhitespace() -> return k + 1
            c == '\n' && blankLineAt(text, k + 1, end) -> return at + 1
            else -> k++
        }
    }
    return -1
}

/**
 * A run of `*` or `_` at [at]: closes what it can on [stack], else opens (CommonMark's flanking
 * rules, simplified). `2*3` and `x**2` are arithmetic, not emphasis; Chinese and Japanese text,
 * with no spaces, still opens.
 */
private fun emphasisRun(text: String, at: Int, end: Int, stack: ArrayList<String>): Int {
    val c = text[at]
    var j = at
    while (j < end && text[j] == c) j++
    val length = j - at
    val prev = if (at > 0) text[at - 1] else null
    val next = if (j < end) text[j] else null
    val leftFlanking = next != null && !next.isWhitespace()
    val rightFlanking = prev != null && !prev.isWhitespace()
    val canOpen: Boolean
    val canClose: Boolean
    if (c == '_') {
        canOpen = leftFlanking && (prev == null || !prev.isLetterOrDigit())
        canClose = rightFlanking && (next == null || !next.isLetterOrDigit())
    } else {
        canOpen = leftFlanking && (prev == null || !prev.isAsciiLetterOrDigit())
        canClose = rightFlanking
    }
    var left = length
    if (canClose) {
        while (left > 0 && stack.isNotEmpty() && stack[stack.lastIndex][0] == c && stack[stack.lastIndex].length <= left) {
            left -= stack.removeAt(stack.lastIndex).length
        }
    }
    if (left == length && length <= 3 && canOpen) {
        if (length >= 2) stack += "$c$c"
        if (length % 2 == 1) stack += c.toString()
    }
    return j
}

/** A run of `~` at [at]: `~~` closes or opens a strikethrough. */
private fun strikeRun(text: String, at: Int, end: Int, stack: ArrayList<String>): Int {
    var j = at
    while (j < end && text[j] == '~') j++
    if (j - at != 2) return j
    val prev = if (at > 0) text[at - 1] else null
    val next = if (j < end) text[j] else null
    val canClose = prev != null && !prev.isWhitespace()
    val canOpen = next != null && !next.isWhitespace()
    if (canClose && stack.isNotEmpty() && stack[stack.lastIndex] == "~~") {
        stack.removeAt(stack.lastIndex)
    } else if (canOpen) {
        stack += "~~"
    }
    return j
}

/** What closes the marks left open at the end, and where a marker with nothing after it starts (-1: none). */
private class Closing(val closers: String, val danglingAt: Int)

private val NOTHING_TO_CLOSE = Closing("", -1)

/** The closers for the inline marks still open in text[from, end) - innermost first. */
private fun closersFor(text: String, from: Int): Closing {
    val end = text.length
    // Table rows settle cell by cell.
    if (from >= end || isPipeLine(text, from, end)) return NOTHING_TO_CLOSE
    val stack = ArrayList<String>()
    var code = ""
    var dangling = -1
    var i = from
    var lineStart = true
    loop@ while (i < end) {
        if (lineStart) {
            lineStart = false
            i = skipLineMarkers(text, i, end)
            continue
        }
        val c = text[i]
        when {
            c == '\n' -> {
                lineStart = true
                i++
            }
            c == '\\' -> i += 2
            c == '`' -> {
                val after = codeSpanEnd(text, i, end)
                if (after < 0) {
                    var run = 0
                    while (i + run < end && text[i + run] == '`') run++
                    if (isBlank(text, i + run, end)) dangling = i else code = "`".repeat(run)
                    break@loop
                }
                i = after
            }
            c == '$' -> {
                val after = mathSpanEnd(text, i, end)
                // Open math (held back, or shown as written once its moment is up): leave it be.
                if (after < 0) break@loop
                if (after == end && after == i + 1) dangling = i
                i = after
            }
            c == '*' || c == '_' || c == '~' -> {
                val depth = stack.size
                val after = if (c == '~') strikeRun(text, i, end, stack) else emphasisRun(text, i, end, stack)
                // A marker run at the very end that closes nothing has nothing to mark yet.
                if (after == end && stack.size == depth) dangling = i
                i = after
            }
            else -> i++
        }
    }
    if (code.isEmpty() && stack.isEmpty() && dangling < 0) return NOTHING_TO_CLOSE
    val closers = StringBuilder(code)
    for (k in stack.indices.reversed()) closers.append(stack[k])
    return Closing(closers.toString(), dangling)
}
