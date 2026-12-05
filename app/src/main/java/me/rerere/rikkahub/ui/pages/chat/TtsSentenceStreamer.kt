package me.rerere.rikkahub.ui.pages.chat

/**
 * SOTA round C - sentence streamer for speak-while-generating TTS (streaming voice).
 *
 * Delta-based state machine: callers feed text deltas as the assistant writes, and get
 * back fully completed sentences to speak (append mode). Fenced code blocks are dropped
 * entirely so code is never read aloud; short fragments merge into the next sentence
 * ([minChars]); long unpunctuated runs split at [maxChars]. [finish] flushes the
 * remainder and resets for the next turn.
 *
 * Boundary rules:
 * - CJK terminators (。！？) end a sentence immediately.
 * - Latin terminators (.!?…) end a sentence when followed by whitespace, a closing
 *   quote/bracket, or (on [finish] only) the end of the buffer - so "3.14" and a
 *   mid-stream "wait." do not fragment.
 * - A blank line (paragraph break) ends a sentence. Single newlines do not (markdown
 *   wraps mid-sentence); they are preserved and trimmed at emission.
 */
class TtsSentenceStreamer(
    private val minChars: Int = 6,
    private val maxChars: Int = 400,
) {
    private companion object {
        const val MAX_PENDING = 4096
        const val HARD_TERMINATORS = "。！？"
        const val SOFT_TERMINATORS = ".!?…"
        const val TRAILING_OK = "\"'”’)]}」』）】"
    }

    private val pending = StringBuilder()
    private val fenceProbe = StringBuilder()
    private var probing = false
    private var inFence = false
    private var droppingLine = false
    private var atLineStart = true

    /** Feed the next text delta; returns newly completed sentences to speak. */
    fun feedDelta(delta: String): List<String> {
        for (c in delta) appendChar(c)
        val out = ArrayList<String>()
        if (pending.isNotEmpty()) extract(out, flush = false)
        if (pending.length > MAX_PENDING) {
            val rest = pending.toString().trim()
            pending.clear()
            if (rest.isNotBlank()) out += splitForSpeech(rest)
        }
        return out
    }

    /** Flush the tail (turn finished); also resets all state for the next turn. */
    fun finish(): List<String> {
        val out = ArrayList<String>()
        if (probing) {
            if (!inFence) pending.append(fenceProbe)
            fenceProbe.clear()
            probing = false
        }
        extract(out, flush = true)
        val rest = pending.toString().trim()
        pending.clear()
        inFence = false
        droppingLine = false
        atLineStart = true
        if (rest.isNotBlank()) out += splitForSpeech(rest)
        return out
    }

    fun reset() {
        pending.clear()
        fenceProbe.clear()
        probing = false
        inFence = false
        droppingLine = false
        atLineStart = true
    }

    private fun appendChar(c: Char) {
        if (droppingLine) {
            if (c == '\n') {
                droppingLine = false
                atLineStart = true
            }
            return
        }
        if (probing) {
            if (c == '\n') {
                if (!inFence) pending.append(fenceProbe).append('\n')
                fenceProbe.clear()
                probing = false
                atLineStart = true
                return
            }
            if (fenceProbe.length < 3 && (c == '`' || c == '~') && fenceProbe.all { it == c }) {
                fenceProbe.append(c)
                if (fenceProbe.length == 3) {
                    inFence = !inFence
                    fenceProbe.clear()
                    probing = false
                    droppingLine = true
                }
                return
            }
            if (inFence) {
                droppingLine = true
            } else {
                pending.append(fenceProbe).append(c)
                atLineStart = false
            }
            fenceProbe.clear()
            probing = false
            return
        }
        if (inFence) {
            if (c == '\n') {
                atLineStart = true
            } else if (atLineStart && (c == '`' || c == '~')) {
                probing = true
                fenceProbe.append(c)
                atLineStart = false
            }
            return
        }
        if (c == '\n') {
            pending.append(c)
            atLineStart = true
            return
        }
        if (atLineStart && (c == '`' || c == '~')) {
            probing = true
            fenceProbe.append(c)
            atLineStart = false
            return
        }
        pending.append(c)
        atLineStart = false
    }

    private fun extract(out: MutableList<String>, flush: Boolean) {
        var start = 0
        var i = 0
        while (i < pending.length) {
            val c = pending[i]
            var boundary = 0
            when {
                c in HARD_TERMINATORS -> boundary = 1 + trailingCloserCount(i + 1)
                c in SOFT_TERMINATORS -> {
                    val next = pending.getOrNull(i + 1)
                    if (next != null && (next.isWhitespace() || next in TRAILING_OK)) {
                        boundary = 1 + trailingCloserCount(i + 1)
                    } else if (next == null && flush) {
                        boundary = 1
                    }
                }
                c == '\n' && pending.getOrNull(i + 1) == '\n' -> boundary = 2
            }
            if (boundary > 0) {
                val piece = pending.substring(start, i + boundary).trim()
                if (piece.isNotBlank() && (piece.length >= minChars || flush)) {
                    out += splitForSpeech(piece)
                    start = i + boundary
                }
            }
            i += if (boundary > 0) boundary else 1
        }
        if (start > 0) pending.delete(0, start)
    }

    /** Consecutive closing quotes/brackets right after a terminator belong to the sentence. */
    private fun trailingCloserCount(from: Int): Int {
        var count = 0
        var j = from
        while (true) {
            val ch = pending.getOrNull(j) ?: break
            if (ch in TRAILING_OK) {
                count++
                j++
            } else {
                break
            }
        }
        return count
    }

    private fun splitForSpeech(text: String): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val chunks = ArrayList<String>()
        var rest = text
        while (rest.length > maxChars) {
            val window = rest.substring(0, maxChars)
            val cut = window.lastIndexOfAny(charArrayOf(' ', ',', '，', '、', ';', '；'))
                .takeIf { it > maxChars / 2 } ?: maxChars
            chunks += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotBlank()) chunks += rest
        return chunks
    }
}
