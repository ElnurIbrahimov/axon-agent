package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * C1: a reply that arrives in bursts is revealed at a steady, frame-synced pace, a whole word at a
 * time; D2: the frame clock may stop once nothing moves.
 */
class StreamPacerTest {

    private fun words(n: Int) = (1..n).joinToString(" ") { "word$it" } + " "

    /** The longest word plus its space in [words] up to 999 words. */
    private val longestWord = "word100 ".length

    /**
     * Runs [pacer] frame by frame at [hz] from [fromMs] to [toMs]; [text] and [streaming] say what
     * has arrived by each frame, [onFrame] sees the pacer after it.
     */
    private fun run(
        pacer: StreamPacer,
        hz: Int,
        fromMs: Long,
        toMs: Long,
        text: (Long) -> String,
        streaming: (Long) -> Boolean = { true },
        onFrame: (Long) -> Unit = {},
    ) {
        var i = 0L
        while (true) {
            val t = fromMs + i * 1000 / hz
            if (t > toMs) return
            pacer.frame(text(t), streaming(t), t)
            onFrame(t)
            i++
        }
    }

    /** [full] arriving [chunk] characters every 50 ms from time 0, as the same strings each time. */
    private class Arrival(val full: String, chunk: Int) {
        private val pieces = (chunk..full.length step chunk).map { full.substring(0, it) }.let {
            if (it.lastOrNull()?.length == full.length) it else it + full
        }

        fun at(t: Long): String = pieces[(t / 50).toInt().coerceAtMost(pieces.lastIndex)]

        fun streamingAt(t: Long): Boolean = (t / 50).toInt() < pieces.lastIndex
    }

    @Test
    fun `a burst is spread over many frames, never shown all at once`() {
        val full = words(40)
        val pacer = StreamPacer()

        run(pacer, 120, 0, 100, text = { full })

        assertTrue("revealed ${pacer.revealed} of ${full.length}", pacer.revealed in 1..full.length / 4)
    }

    @Test
    fun `a burst after a silence comes out at a steady, eased speed`() {
        val burst = words(60)
        assertTrue(burst.length >= 400)
        val pacer = StreamPacer()
        var lastT = -1L
        var lastRevealed = 0
        var lastSpeed = 0.0
        var at50ms = -1

        run(pacer, 120, 0, 3_000, text = { t -> if (t < 600) "" else burst }) { t ->
            if (lastT >= 0) {
                val dt = t - lastT
                val step = pacer.revealed - lastRevealed
                assertTrue(
                    "frame at $t revealed $step characters",
                    step <= StreamPacer.MAX_CPS * dt / 1000.0 + longestWord,
                )
                assertTrue(
                    "speed jumped ${pacer.speedCps - lastSpeed} at $t",
                    abs(pacer.speedCps - lastSpeed) <= 0.1 * StreamPacer.MAX_CPS,
                )
            }
            if (at50ms < 0 && t >= 650) at50ms = pacer.revealed
            lastT = t
            lastRevealed = pacer.revealed
            lastSpeed = pacer.speedCps
        }

        assertTrue("50 ms after the burst: $at50ms of ${burst.length}", at50ms < burst.length / 4)
        assertEquals(burst.length, pacer.revealed)
    }

    @Test
    fun `the reveal is the same at 60 and 120 frames a second`() {
        val arrival = Arrival(words(100), chunk = 10)
        val at60 = HashMap<Long, Int>()
        val at120 = HashMap<Long, Int>()
        val p60 = StreamPacer()
        val p120 = StreamPacer()

        run(p60, 60, 0, 5_000, text = arrival::at, streaming = arrival::streamingAt) { t -> if (t % 50 == 0L) at60[t] = p60.revealed }
        run(p120, 120, 0, 5_000, text = arrival::at, streaming = arrival::streamingAt) { t -> if (t % 50 == 0L) at120[t] = p120.revealed }

        assertTrue(at60.size > 50)
        at60.forEach { (t, revealed) ->
            val other = at120.getValue(t)
            assertTrue("at $t ms: $revealed at 60 Hz, $other at 120 Hz", abs(revealed - other) <= longestWord + 1)
        }
        assertEquals(arrival.full.length, p60.revealed)
        assertEquals(arrival.full.length, p120.revealed)
    }

    @Test
    fun `at a steady 200 characters a second the text stays under 400 ms behind`() {
        val arrival = Arrival(words(120), chunk = 10)
        val pacer = StreamPacer()
        var worst = 0L

        run(pacer, 120, 0, 4_000, text = arrival::at, streaming = arrival::streamingAt) { t ->
            if (t >= 1_000 && arrival.streamingAt(t) && pacer.revealed > 0) {
                // The newest character on screen arrived with chunk (revealed - 1) / 10.
                val arrivedAt = ((pacer.revealed - 1) / 10) * 50L
                worst = maxOf(worst, t - arrivedAt)
            }
        }

        assertTrue("worst lag $worst ms", worst in 1 until 400)
    }

    @Test
    fun `when the stream ends the rest keeps its pace, neither dumped nor crawling`() {
        val arrival = Arrival(words(60), chunk = 10)
        val endAt = (arrival.full.length / 10) * 50L
        val pacer = StreamPacer()
        var speedAtEnd = -1.0
        var lastT = -1L
        var lastRevealed = 0
        var doneAt = -1L

        run(pacer, 120, 0, endAt + 3_000, text = arrival::at, streaming = arrival::streamingAt) { t ->
            if (!arrival.streamingAt(t)) {
                if (speedAtEnd < 0) speedAtEnd = pacer.speedCps
                val dt = t - lastT
                assertTrue(pacer.revealed - lastRevealed <= StreamPacer.MAX_CPS * dt / 1000.0 + longestWord)
                if (pacer.revealed < arrival.full.length) {
                    assertTrue("slowed to ${pacer.speedCps} from $speedAtEnd", pacer.speedCps >= speedAtEnd - 1e-6)
                } else if (doneAt < 0) {
                    doneAt = t
                }
            }
            lastT = t
            lastRevealed = pacer.revealed
        }

        assertTrue("the rest was still coming out ${doneAt - endAt} ms after the end", doneAt in endAt..endAt + 1_000)
    }

    @Test
    fun `every reveal ends on a word boundary`() {
        val full = words(60)
        val pacer = StreamPacer()
        run(pacer, 120, 0, 2_000, text = { full }) {
            val r = pacer.revealed
            assertTrue("cut mid-word at $r", r == 0 || r == full.length || full[r].isWhitespace() || full[r - 1].isWhitespace())
        }
    }

    @Test
    fun `a word still arriving is held back until it is complete`() {
        val pacer = StreamPacer()
        run(pacer, 120, 0, 1_000, text = { "hello wor" })
        assertTrue(pacer.revealed <= "hello ".length)

        run(pacer, 120, 1_000, 2_000, text = { "hello wor" }, streaming = { false })
        assertEquals("hello wor".length, pacer.revealed)
    }

    @Test
    fun `last words that arrive together with the end of the stream do not pop in at once`() {
        val pacer = StreamPacer()
        val start = words(20)
        // The stream catches up fully, then pauses long enough for every fade mark to expire.
        run(pacer, 120, 0, 2_000, text = { start })
        assertEquals(start.length, pacer.revealed)
        val full = start + " " + words(200)

        pacer.frame(full, streaming = false, nowMs = 2_008)

        assertTrue("the tail comes out over frames, not at once", pacer.revealed < full.length)
        run(pacer, 120, 2_016, 6_000, text = { full }, streaming = { false })
        assertEquals(full.length, pacer.revealed)
        // Once out, a later edit shows at once again.
        val edited = "$full and an edit"
        pacer.frame(edited, streaming = false, nowMs = 10_000)
        assertEquals(edited.length, pacer.revealed)
    }

    @Test
    fun `text that shrinks, or changes while nothing streams, is shown as it is at once`() {
        val pacer = StreamPacer()
        run(pacer, 120, 0, 200, text = { words(30) })
        pacer.frame("short", streaming = true, nowMs = 208)
        assertEquals(5, pacer.revealed)
        assertTrue(pacer.marks.isEmpty())

        val idle = StreamPacer(initialLength = 5)
        idle.frame("short and then an edit", streaming = false, nowMs = 0)
        assertEquals("short and then an edit".length, idle.revealed)
    }

    @Test
    fun `each reveal step is marked for the fade and the marks expire after it`() {
        val full = words(40)
        val pacer = StreamPacer()
        var firstMark: Int? = null
        run(pacer, 120, 0, 2_000, text = { full }) {
            if (firstMark == null && pacer.marks.isNotEmpty()) firstMark = pacer.marks.first().start
            pacer.marks.forEach { mark -> assertTrue(it - mark.atMs < 280) }
        }
        assertEquals(0, firstMark)
        assertEquals(full.length, pacer.revealed)
        assertTrue(pacer.marks.isEmpty())
    }

    @Test
    fun `the frame clock may stop once nothing moves and nothing has arrived for half a second`() {
        val text = "Hello there, a few words "
        val pacer = StreamPacer()
        var idleFrom = -1L
        run(pacer, 120, 0, 1_500, text = { text }) { t ->
            val idle = pacer.isIdle(text, true, t)
            if (t < 500) assertFalse("idle at $t ms while text had just arrived", idle)
            if (idle && idleFrom < 0) idleFrom = t
            if (idleFrom >= 0) assertTrue("idle again after it had stopped, at $t", idle)
        }
        assertEquals(text.length, pacer.revealed)
        assertTrue("idle from $idleFrom", idleFrom in 500..800)

        // New text wakes it.
        val more = "$text and more "
        pacer.rest()
        pacer.frame(more, streaming = true, nowMs = 2_000)
        assertFalse(pacer.isIdle(more, true, 2_000))
        // A finished reply with everything out and no fade left is idle at once.
        run(pacer, 120, 2_008, 3_000, text = { more }, streaming = { false })
        assertTrue(pacer.isIdle(more, false, 3_000))
    }

    @Test
    fun `a held reply typed in comes out a whole word at a time, steadily, over the time it is given`() {
        val full = words(60)
        val pacer = StreamPacer(initialLength = 0).apply { typeIn(800) }
        var last = 0
        run(pacer, 120, 0, 1_500, text = { full }, streaming = { false }) { t ->
            val r = pacer.revealed
            if (t == 0L) assertEquals("nothing all at once", 0, r)
            assertTrue("whole words only at $t: $r", r == 0 || r == full.length || full[r] == ' ' || full[r - 1] == ' ')
            assertTrue("never goes back", r >= last)
            last = r
            val due = full.length * t / 800.0
            if (t < 800) {
                assertTrue("steady at $t: $r of ${full.length}, due $due", r < full.length && due - r in 0.0..longestWord.toDouble())
                assertFalse("still moving at $t", pacer.isIdle(full, false, t))
            }
            if (t >= 810) assertEquals("all out by its time, at $t", full.length, r)
        }
        assertTrue(pacer.isIdle(full, false, 1_500))
    }
}
