package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.ui.components.richtext.RevealMark
import me.rerere.rikkahub.ui.components.richtext.StreamFx
import me.rerere.rikkahub.ui.components.richtext.StreamTail
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Reveals a reply that arrives in uneven bursts at a steady pace, one display frame at a time (C1).
 * A reveal point moves at a speed that eases - never jumps - toward the speed that would keep it
 * about [TARGET_LAG_MS] behind what has arrived, between [MIN_CPS] and [MAX_CPS] (faster only
 * when more than [MAX_LAG_MS] of text is waiting). The screen shows whole words up to that point,
 * and a word still arriving is held back. The pace depends on time, not on the frame rate, so 60
 * and 120 Hz reveal the same text at the same moment. When the stream ends the rest comes out at
 * the pace it had: it is neither dumped nor left to crawl.
 *
 * It used to reveal a fifth of the backlog every 50 ms: the speed followed the backlog, so a burst
 * surged out and then crawled, on a timer not aligned to frames (G1).
 *
 * A reply that arrives whole (a room member's held reply at its turn) can instead [typeIn]: it
 * comes out at one steady pace over the time it is given, a whole word at a time.
 */
class StreamPacer(initialLength: Int = 0) {

    /** Characters on screen. */
    var revealed: Int = initialLength
        private set

    private val _marks = ArrayList<RevealMark>()

    /** When each fresh step appeared; its words fade in by that time. */
    val marks: List<RevealMark> get() = _marks

    /** The reveal speed, characters a second. */
    var speedCps: Double = 0.0
        private set

    /** Changes whenever [revealed] or [marks] do, so the screen is updated only then. */
    var version: Int = 0
        private set

    /** The reveal point; [revealed] is the last word boundary at or before it. */
    private var point: Double = initialLength.toDouble()
    private var lastFrameMs = NO_FRAME
    private var lastArrivalMs = NO_FRAME
    private var lastFull: String? = null

    /** This reply streamed and its last words are not all out yet. */
    private var finishing = false

    /** A reply typing in: how long it is given (0 = not typing in), and its pace once known. */
    private var typeInMs = 0L
    private var typeInCps = 0.0

    /** The text was replaced rather than extended: show [length] characters as they are. */
    fun showAll(length: Int) {
        revealed = length
        point = length.toDouble()
        _marks.clear()
        typeInMs = 0L
        version++
    }

    /**
     * The text arrived whole and types in from here to its end over [durationMs], at one steady
     * pace, a whole word at a time (a room member's held reply at its turn).
     */
    fun typeIn(durationMs: Long) {
        typeInMs = durationMs
        typeInCps = 0.0
    }

    /** A reply typing in is shown whole now (animations went off): [length] characters. */
    fun endTypeIn(length: Int) {
        if (typeInMs > 0) showAll(length)
    }

    /** The frame clock stopped (nothing moved); the next frame starts afresh instead of catching up. */
    fun rest() {
        lastFrameMs = NO_FRAME
    }

    /** Moves the reveal on to the frame at [nowMs]. [full] is everything received so far; more may come while [streaming]. */
    fun frame(full: String, streaming: Boolean, nowMs: Long) {
        val dtMs = if (lastFrameMs == NO_FRAME) 0L else (nowMs - lastFrameMs).coerceIn(0L, MAX_FRAME_MS)
        lastFrameMs = nowMs
        if (_marks.removeAll { nowMs - it.atMs >= StreamTail.FADE_MS }) version++
        if (full !== lastFull) {
            val previous = lastFull
            lastFull = full
            if (previous == null || full.length > previous.length) lastArrivalMs = nowMs
            if (full.length < revealed) {
                // Regenerated or edited: show the new text as it is.
                showAll(full.length)
                return
            }
            if (previous != null && !full.regionMatches(0, previous, 0, revealed)) {
                // Rewritten where it is already on screen (a transformation, a citation closing):
                // keep about as much on screen as before instead of showing all the rest at once.
                val keep = (revealed + full.length - previous.length).coerceIn(0, full.length)
                revealed = wordFloor(full, keep, 0, full.length)
                point = revealed.toDouble()
                _marks.clear()
                version++
            }
        }
        if (typeInMs > 0 && !streaming) {
            typeInFrame(full, dtMs, nowMs)
            return
        }
        if (streaming) finishing = true
        val limit = revealLimit(full, streaming)
        if (revealed >= limit) {
            // Nothing to show yet: the speed settles back, so the next burst starts gently.
            point = revealed.toDouble()
            speedCps = eased(speedCps, MIN_CPS, dtMs)
            if (!streaming && revealed >= full.length) finishing = false
            return
        }
        if (!streaming && !finishing && _marks.isEmpty()) {
            // Not a stream that just ended - an edit or a reload. No animation. (A stream whose
            // last words arrive with its end used to land here too, and they popped in at once.)
            revealed = full.length
            point = revealed.toDouble()
            version++
            return
        }
        val backlog = limit - point
        val cap = max(MAX_CPS, backlog * 1000.0 / MAX_LAG_MS)
        var want = (backlog * 1000.0 / TARGET_LAG_MS).coerceIn(MIN_CPS, cap)
        // Once the stream has ended the rest keeps the pace it had: it neither crawls nor dumps.
        if (!streaming) want = max(want, min(speedCps, cap))
        val k = 1.0 - exp(-dtMs / SPEED_EASE_MS)
        val v0 = speedCps
        // The exact distance covered at a speed easing from v0 toward want over this frame, so a
        // frame of 8 ms and one of 17 ms move the text the same way.
        val travel = want * dtMs / 1000.0 + (v0 - want) * (SPEED_EASE_MS / 1000.0) * k
        speedCps = v0 + (want - v0) * k
        point = min(point + max(travel, 0.0), limit.toDouble())
        val next = wordFloor(full, point.toInt(), revealed, limit)
        if (next > revealed) {
            val last = _marks.lastOrNull()
            if (last == null || nowMs - last.atMs >= MARK_MERGE_MS) _marks += RevealMark(revealed, nowMs)
            revealed = next
            version++
        }
        if (!streaming && revealed >= full.length) finishing = false
    }

    /** One frame of a type-in: the reveal point moves at its steady pace; the last word ends it. */
    private fun typeInFrame(full: String, dtMs: Long, nowMs: Long) {
        if (typeInCps == 0.0) typeInCps = max(full.length - revealed, 1) * 1000.0 / typeInMs
        point = min(point + typeInCps * dtMs / 1000.0, full.length.toDouble())
        val next = wordFloor(full, point.toInt(), revealed, full.length)
        if (next > revealed) {
            val last = _marks.lastOrNull()
            if (last == null || nowMs - last.atMs >= MARK_MERGE_MS) _marks += RevealMark(revealed, nowMs)
            revealed = next
            version++
        }
        if (revealed >= full.length) typeInMs = 0L
    }

    /**
     * Nothing moves: everything that can be shown is, no fade is running, and - while the stream
     * goes on - nothing has arrived for [IDLE_AFTER_MS] (a tool call, a pause). The frame clock
     * can stop until the text changes (D2).
     */
    fun isIdle(full: String, streaming: Boolean, nowMs: Long): Boolean =
        _marks.isEmpty() &&
            revealed >= revealLimit(full, streaming) &&
            (!streaming || lastArrivalMs == NO_FRAME || nowMs - lastArrivalMs >= IDLE_AFTER_MS)

    companion object {
        /** How far behind what has arrived the reveal aims to sit. */
        const val TARGET_LAG_MS = 150.0

        /** The slowest pace, characters a second (the last words of a slow model still come out). */
        const val MIN_CPS = 40.0

        /** The fastest pace while less than [MAX_LAG_MS] of text waits. */
        const val MAX_CPS = 1200.0

        /** Past this much waiting the pace may exceed [MAX_CPS], so a very fast model is not left far behind. */
        const val MAX_LAG_MS = 1000.0

        /** How quickly the speed follows its aim (time constant): no frame changes it by a tenth of [MAX_CPS]. */
        const val SPEED_EASE_MS = 170.0

        /** A longer gap between frames (the app was in the background) counts as this long. */
        const val MAX_FRAME_MS = 64L

        /** Steps closer together than this share one fade mark. */
        const val MARK_MERGE_MS = 32L

        /** While streaming, the frame clock stops once nothing has arrived for this long. */
        const val IDLE_AFTER_MS = 500L

        /** A word still arriving is held back - unless it is this long (URLs, code). */
        const val MAX_HELD_WORD = 48

        private const val NO_FRAME = Long.MIN_VALUE

        private fun eased(speed: Double, toward: Double, dtMs: Long): Double =
            speed + (toward - speed) * (1.0 - exp(-dtMs / SPEED_EASE_MS))

        /** How far the reveal may go now: all of it once the stream has ended, else up to the word still arriving. */
        internal fun revealLimit(full: String, streaming: Boolean): Int {
            if (!streaming) return full.length
            var i = full.length
            while (i > 0) {
                val c = full[i - 1]
                if (c.isWhitespace() || isCjk(c)) return i
                if (full.length - i >= MAX_HELD_WORD) return full.length
                i--
            }
            return if (full.length >= MAX_HELD_WORD) full.length else 0
        }

        /** The last word boundary at or before [at], not before [from]; a very long word streams through. */
        private fun wordFloor(full: String, at: Int, from: Int, limit: Int): Int {
            if (at >= limit) return limit
            var i = at
            while (i > from && !isBoundary(full, i)) {
                if (at - i >= MAX_HELD_WORD) return at
                i--
            }
            return max(i, from)
        }

        /** Between words: at whitespace, and around every Chinese, Japanese or Korean character (they have no spaces). */
        private fun isBoundary(full: String, i: Int): Boolean {
            if (i <= 0 || i >= full.length) return true
            val before = full[i - 1]
            val at = full[i]
            return at.isWhitespace() || before.isWhitespace() || isCjk(at) || isCjk(before)
        }

        private fun isCjk(c: Char): Boolean {
            val block = Character.UnicodeBlock.of(c)
            return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
                block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS ||
                block == Character.UnicodeBlock.HIRAGANA ||
                block == Character.UnicodeBlock.KATAKANA ||
                block == Character.UnicodeBlock.HANGUL_SYLLABLES
        }
    }
}

class PacedText(
    val text: String,
    val tail: StreamTail?,
    /** Per-frame fade and caret for this reply; null with animations off, and once the reply has settled. */
    val fx: StreamFx? = null,
    /**
     * Everything received is on screen and the stream has ended: the moment for the finish beat
     * (actions, haptic). Always true with animations off.
     */
    val revealComplete: Boolean = true,
)

/** What the reveal loop last put on screen; [idle] while its frame clock is stopped. */
private class PacerView(val text: String, val tail: StreamTail?, val idle: Boolean)

/**
 * [full] as it should be on screen right now. Only growth after the first composition is paced,
 * so finished replies and reopened chats render at once; with system animations off the text is
 * passed straight through. The reveal, the fades and the caret all run on one frame clock, which
 * stops while nothing moves.
 *
 * [typeInMs] > 0 when first composed: the text arrived whole and types in over that long
 * ([StreamPacer.typeIn]); never with animations off, where it is whole at once.
 */
@Composable
fun rememberPacedText(full: String, streaming: Boolean, typeInMs: Long = 0L): PacedText {
    // Live: turning "Remove animations" on or off applies to a reply already on screen.
    val animationsOff = me.rerere.rikkahub.ui.hooks.rememberReducedMotion()
    val typing = remember { typeInMs > 0 && !animationsOff && full.isNotEmpty() }
    val pacer = remember {
        StreamPacer(initialLength = if (typing) 0 else full.length).also { if (typing) it.typeIn(typeInMs) }
    }
    // A finished reply starts at rest, so its first frame changes nothing on screen.
    var view by remember { mutableStateOf(PacerView(if (typing) "" else full, null, idle = !streaming && !typing)) }
    val latestFull by rememberUpdatedState(full)
    val latestStreaming by rememberUpdatedState(streaming)
    // The frame time the fades and the caret are drawn at (the clock the marks are made on).
    val clock = remember { mutableLongStateOf(0L) }
    LaunchedEffect(pacer, animationsOff) {
        if (animationsOff) {
            // A type-in cut short stays whole when animations come back.
            pacer.endTypeIn(latestFull.length)
            return@LaunchedEffect
        }
        var shownVersion = pacer.version
        while (true) {
            val resting = withFrameNanos { frameNanos ->
                val now = frameNanos / 1_000_000L
                val text = latestFull
                val live = latestStreaming
                // Named for the streaming frame benchmark (benchmark/StreamingFrameBenchmark).
                android.os.Trace.beginSection("Axon.reveal")
                try {
                    pacer.frame(text, live, now)
                } finally {
                    android.os.Trace.endSection()
                }
                clock.longValue = now
                val idle = pacer.isIdle(text, live, now)
                if (pacer.version != shownVersion || idle != view.idle) {
                    shownVersion = pacer.version
                    val marks = pacer.marks
                    view = PacerView(
                        text = if (pacer.revealed >= text.length) text else text.substring(0, pacer.revealed),
                        tail = if (marks.isEmpty()) null else StreamTail(marks.toList(), now, pacer.revealed),
                        idle = idle,
                    )
                }
                if (idle) text to live else null
            }
            if (resting != null) {
                // Nothing moves (D2): stop the frame clock until the text or the stream changes.
                pacer.rest()
                snapshotFlow { latestFull to latestStreaming }
                    .first { (text, live) -> live != resting.second || text != resting.first }
            }
        }
    }
    if (animationsOff) return PacedText(full, null, null, revealComplete = true)
    val shown = view
    // The loop catches up on its next frame; meanwhile never show more than there is.
    val text = if (shown.text.length > full.length) full else shown.text
    val writing = streaming || text.length < full.length
    // The caret shows while the reply is being written, and fades during a pause or a tool call.
    val caret = animateFloatAsState(
        targetValue = if (writing && !shown.idle) 1f else 0f,
        animationSpec = tween(150),
        label = "caret",
    )
    val caretGone by remember(caret) { derivedStateOf { caret.value == 0f } }
    val fx = remember(clock, caret) { StreamFx(clock, caret) }
    // Settled (G13): nothing left to reveal, no fade, no caret. History keeps no streaming
    // machinery, and its blocks do not replay their entrance.
    val settled = !writing && shown.tail == null && caretGone
    return PacedText(
        text = text,
        tail = shown.tail,
        fx = if (settled) null else fx,
        revealComplete = !streaming && text.length >= full.length,
    )
}

/**
 * About how long after a reply ends its last words are still coming out (at the pace they had,
 * about [StreamPacer.TARGET_LAG_MS] behind, plus a word). Prefer [PacedText.revealComplete],
 * which says exactly when.
 */
fun replyRevealTailMs(): Long = 250L
