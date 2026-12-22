package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.SentContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.MessageDto
import me.rerere.rikkahub.web.dto.toDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A cloud chat's history goes out as it went out before: each user message keeps the `<context>`
 * block it was sent with (UIMessage.sentContext) and later requests send it there again. Without
 * it the previous user message lost its block every turn, so the provider re-read the whole
 * previous turn uncached and Claude refused the thinking it had written after it. The chat's
 * first block (the base) carries everything and each later one only what is new, so the request
 * does not grow by a whole block every turn.
 */
class SentContextWireTest {

    private fun user(text: String, sent: SentContext? = null) =
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)), sentContext = sent)

    private fun assistant(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

    private val system = UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("stable prefix")), isSynthetic = true)

    private fun UIMessage.texts() = parts.filterIsInstance<UIMessagePart.Text>().map { it.text }

    private fun List<UIMessage>.count(text: String) =
        sumOf { message -> message.texts().sumOf { part -> part.windowed(text.length).count { it == text } } }

    private fun base(text: String, memoryIds: List<Int> = emptyList(), day: String = "2026-12-12", sections: Map<String, Int> = emptyMap()) =
        SentContext(text, base = true, memoryIds = memoryIds, day = day, sections = sections)

    private fun delta(text: String, memoryIds: List<Int> = emptyList(), day: String = "2026-12-12", sections: Map<String, Int> = emptyMap()) =
        SentContext(text, memoryIds = memoryIds, day = day, sections = sections)

    @Test
    fun `an earlier user message goes out with the block it was sent with`() {
        val stored = listOf(system, user("first question", sent = base("Today is Monday.")), assistant("an answer"), user("second question"))

        val wire = buildWireMessages(stored, "Today is Tuesday.", carrySentContext = true)

        assertEquals(listOf("<context>\nToday is Monday.\n</context>\n\n", "first question"), wire[1].texts())
        assertEquals(listOf("<context>\nToday is Tuesday.\n</context>\n\n", "second question"), wire[3].texts())
    }

    @Test
    fun `the earlier message is sent byte for byte as the turn before sent it`() {
        // Turn 1 sends the first question with its block and stores the block on it; turn 2 must
        // start with exactly what turn 1 sent.
        val first = user("first question")
        val turn1 = buildWireMessages(listOf(system, first), "Today is Monday.", carrySentContext = true)
        val stored = withSentContextsStored(listOf(system, first), mapOf(first.id to base("Today is Monday."))) +
            assistant("an answer") + user("second question")
        val turn2 = buildWireMessages(stored, "", carrySentContext = true)

        assertEquals(turn1.map { it.role to it.parts }, turn2.take(turn1.size).map { it.role to it.parts })
    }

    @Test
    fun `a new base this turn stores on an earlier message rides the request at once`() {
        val first = user("first question")
        val stored = listOf(system, first, assistant("an answer"), user("second question"))
        val wire = buildWireMessages(stored, "", carrySentContext = true, newContexts = mapOf(first.id to base("BASE")))
        assertEquals(listOf("<context>\nBASE\n</context>\n\n", "first question"), wire[1].texts())
    }

    @Test
    fun `without carrying (rooms, a model on the phone) and for older messages nothing is added`() {
        val stored = listOf(system, user("first question", sent = base("Today is Monday.")), assistant("an answer"), user("second question"))
        assertEquals(listOf("first question"), buildWireMessages(stored, "Today is Tuesday.").let { it[1].texts() })

        val older = listOf(system, user("first question"), assistant("an answer"), user("second question"))
        assertEquals(listOf("first question"), buildWireMessages(older, "Today is Tuesday.", carrySentContext = true)[1].texts())
    }

    @Test
    fun `the newest message gets only its fresh block, never its stored one too`() {
        val stored = listOf(system, user("question", sent = base("Today is Monday.")))
        val wire = buildWireMessages(stored, "Today is Monday.", carrySentContext = true)
        assertEquals(listOf("<context>\nToday is Monday.\n</context>\n\n", "question"), wire[1].texts())
    }

    @Test
    fun `the block rides his message, not a note the app put after it`() {
        val note = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("<research_depth>…</research_depth>")), isSynthetic = true)
        val wire = buildWireMessages(listOf(system, user("question"), note), "BLOCK", carrySentContext = true)
        assertEquals(listOf("<context>\nBLOCK\n</context>\n\n", "question"), wire[1].texts())
        assertEquals(listOf("<research_depth>…</research_depth>"), wire[2].texts())
    }

    @Test
    fun `the block is stored on a real user message only`() {
        val real = user("question")
        val note = user("note").copy(isSynthetic = true)
        val messages = listOf(real, assistant("answer"), note)
        val block = base("Today is Monday.")

        assertEquals(block, withSentContextsStored(messages, mapOf(real.id to block))[0].sentContext)
        assertSame(messages, withSentContextsStored(messages, mapOf(note.id to block)))
        assertSame(messages, withSentContextsStored(messages, mapOf(messages[1].id to block)))
        assertSame(messages, withSentContextsStored(messages, emptyMap()))
    }

    @Test
    fun `a stored block is sent again only once the chat went on after its message`() {
        // An approval, a Continue or a failover: the reply after the message was written with it.
        val block = base("Today is Monday.")
        assertEquals(block, reusableSentContext(listOf(user("q", sent = block), assistant("half"))))
        // A new turn or a regenerate: the message is the last one and gets a fresh block.
        assertNull(reusableSentContext(listOf(assistant("a"), user("q", sent = block))))
        assertNull(reusableSentContext(listOf(user("q"), assistant("half"))))
    }

    @Test
    fun `a new chat's first message carries the base`() {
        val first = user("hi")
        val plan = planSentContext(listOf(first))
        assertEquals(first.id, plan.anchorId)
        assertNull("no delta: the base", plan.carried)
        assertNull(plan.rebaseId)
        // A chat from before blocks were kept: its newest message carries the base, nothing earlier changes.
        assertNull(planSentContext(listOf(user("old"), assistant("a"), user("new"))).carried)
    }

    @Test
    fun `a later message carries a delta over the base and the deltas after it`() {
        val u3 = user("third")
        val window = listOf(
            user("first", sent = base("B", memoryIds = listOf(1, 2), day = "2026-12-11", sections = mapOf("notes" to 1))),
            assistant("a"),
            user("second", sent = delta("D", memoryIds = listOf(3), day = "2026-12-12", sections = mapOf("notes" to 2))),
            assistant("b"),
            u3,
        )
        val plan = planSentContext(window)
        assertEquals(u3.id, plan.anchorId)
        assertNull(plan.rebaseId)
        assertEquals(CarriedContext(setOf(1, 2, 3), "2026-12-12", mapOf("notes" to 2)), plan.carried)
    }

    @Test
    fun `when the base left the request the first surviving message carries a new one`() {
        // The message limit trimmed the message holding the base: its deltas survive alone.
        val u2 = user("second", sent = delta("", memoryIds = listOf(3)))
        val window = listOf(u2, assistant("b"), user("third", sent = delta("D", memoryIds = listOf(4))), assistant("c"), user("fourth"))
        val plan = planSentContext(window)
        assertEquals(u2.id, plan.rebaseId)
        assertEquals("only the deltas after the new base count", setOf(4), plan.carried?.memoryIds)
        val rebased = plan.carried!!.after(base("NEW", memoryIds = listOf(1), day = "2026-12-13", sections = mapOf("notes" to 9)))
        assertEquals(CarriedContext(setOf(4, 1), "2026-12-13", mapOf("notes" to 9)), rebased)
    }

    @Test
    fun `a delta holds only what changed`() {
        val values = mapOf("battery_level" to "50")
        val carried = CarriedContext(
            memoryIds = setOf(1),
            day = "2026-12-12",
            sections = contextSections(style = "", recentChats = "RECENT", notes = "NOTE", values = values),
        )
        fun deltaOf(recent: String = "RECENT", notes: String = "NOTE", newMemories: String = "", day: String = "2026-12-12", battery: String = "50") =
            contextDelta(carried, "", newMemories, recent, notes, mapOf("battery_level" to battery), day, "Today is $day.")

        assertEquals("nothing new, nothing sent", "", deltaOf())
        assertEquals("- he moved to Baku", deltaOf(newMemories = "- he moved to Baku"))
        assertEquals("NOTE 2", deltaOf(notes = "NOTE 2"))
        assertEquals("RECENT 2", deltaOf(recent = "RECENT 2"))
        assertEquals("Today is 2026-12-13.", deltaOf(day = "2026-12-13"))
        assertEquals("battery_level: 49", deltaOf(battery = "49"))
    }

    @Test
    fun `over many turns the request carries each item once`() {
        // Five turns of the same chat on the same day with the same note: the base once, then
        // nothing new; the request grows only by the turns themselves.
        val sections = contextSections("", "", "Standing note", emptyMap())
        val baseText = "Standing note\nToday is Monday."
        var stored = listOf(system)
        var previousWire: List<UIMessage>? = null
        for (turn in 1..5) {
            stored = stored + user("question $turn")
            val plan = planSentContext(stored)
            val text = plan.carried?.let { contextDelta(it, "", "", "", "Standing note", emptyMap(), "2026-12-12", "Today is Monday.") } ?: baseText
            val stamp = if (plan.carried == null) base(text, sections = sections) else delta(text, sections = sections)
            val wire = buildWireMessages(stored, text, carrySentContext = true)
            previousWire?.let { before ->
                assertEquals("turn $turn starts with turn ${turn - 1}'s request", before.map { it.role to it.parts }, wire.take(before.size).map { it.role to it.parts })
            }
            previousWire = wire + assistant("answer $turn")
            stored = withSentContextsStored(stored, mapOf(plan.anchorId!! to stamp)) + assistant("answer $turn")
            assertEquals("turn $turn", 1, wire.count("Standing note"))
            assertEquals("turn $turn", 1, wire.count("Today is"))
        }
    }

    @Test
    fun `a block re-sent on a later day gets today's date in a line of its own`() {
        val monday = java.time.LocalDate.of(2026, 12, 14)
        val block = base("Today is Monday.", day = monday.toString())
        assertNull(staleDayLine(block, monday))
        assertEquals(dateLine(monday.plusDays(1)), staleDayLine(block, monday.plusDays(1)))

        val request = listOf(user("q", sent = block), assistant("half"))
        val noted = withTrailingNote(request, "Today is Tuesday.")
        assertEquals(3, noted.size)
        assertTrue(noted.last().isSynthetic)
        assertEquals(listOf("Today is Tuesday."), noted.last().texts())
        // A Continue already ends the request: the date joins it instead of a second message.
        val continued = request + UIMessage.user("Continue.").copy(isSynthetic = true)
        assertEquals(listOf("Today is Tuesday.", "Continue."), withTrailingNote(continued, "Today is Tuesday.").last().texts())
    }

    @Test
    fun `with a summary at its head the message limit still trims in steps`() {
        // The other edit of earlier turns: the limit moves the request's start a block at a time,
        // never by one message each turn (which would change the prefix every turn).
        val summary = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(ContextCompactionView.SUMMARY_HEADER + "earlier facts")),
            isSynthetic = true,
        )
        val tail = (1..40).map { i -> if (i % 2 == 1) user("q$i") else assistant("a$i") }
        val starts = (21..40).map { n -> (listOf(summary) + tail.take(n)).limitContextKeepingSummary(10)[1].id }
        assertEquals("the summary stays at the head", summary, (listOf(summary) + tail).limitContextKeepingSummary(10).first())
        assertEquals("20 turns of growth move the start 5 times, not 20", 5, starts.distinct().size)
    }

    @Test
    fun `the stored block never reaches the web client`() {
        val message = user("question", sent = base("SECRET-CONTEXT memory of the owner"))
        val json = JsonInstant.encodeToString(MessageDto.serializer(), message.toDto())
        assertFalse(json, json.contains("SECRET-CONTEXT"))
        assertFalse(json, json.contains("sentContext"))
    }

    @Test
    fun `the kept blocks go only when a memory they carry has no stamp now`() {
        val window = listOf(
            user("first question", sent = base("base", memoryIds = listOf(1, 2))),
            assistant("an answer"),
            user("second question", sent = delta("delta", memoryIds = listOf(3))),
            assistant("another answer"),
            // A regenerate: the newest message's own block is replaced, never sent again.
            user("third question", sent = delta("its own", memoryIds = listOf(9))),
        )
        assertEquals(setOf(1, 2, 3), resentMemoryIds(window))
        assertEquals(emptySet<Int>(), resentMemoryIds(listOf(user("only question", sent = base("base", memoryIds = listOf(1))))))

        // The stamps of the memories as served now, the profile's (-1) among them.
        assertTrue("memory 2 was deleted", resentMemoryGone(setOf(1, 2, 3), mapOf(1 to 10, 3 to 30, -1 to 0)))
        assertFalse("all there: the blocks stay", resentMemoryGone(setOf(1, 2, 3), mapOf(1 to 10, 2 to 20, 3 to 30, -1 to 0)))
        assertFalse("a read that failed decides nothing", resentMemoryGone(setOf(1, 2, 3), emptyMap()))
        assertFalse(resentMemoryGone(emptySet(), mapOf(-1 to 0)))
    }

    @Test
    fun `the kept blocks go when the profile lost something after one of them was built`() {
        val old = base("base with the old profile").copy(builtAtMs = 1_000)
        val window = listOf(user("first question", sent = old), assistant("an answer"), user("second question", sent = delta("its own")))
        assertEquals("the newest message's block is not sent again", listOf(old), resentContexts(window))

        assertFalse("nothing was ever forgotten", resentProfileOutdated(listOf(old, base("undated")), forgotAt = null))
        assertTrue("forgotten after it was built", resentProfileOutdated(listOf(old), forgotAt = 2_000))
        assertFalse("built after the profile lost it", resentProfileOutdated(listOf(old.copy(builtAtMs = 2_001)), forgotAt = 2_000))
        assertTrue("a block of an older version says no time", resentProfileOutdated(listOf(base("undated")), forgotAt = 2_000))
    }

    @Test
    fun `a new block counts as newer than the profile change it shows, whatever the clock says`() {
        assertEquals(5_000L, contextBuiltAt(now = 5_000, forgotAt = null))
        assertEquals(5_000L, contextBuiltAt(now = 5_000, forgotAt = 2_000))
        // The clock was set back since: without this the chat dropped its blocks on every turn.
        val stamped = base("new base").copy(builtAtMs = contextBuiltAt(now = 1_500, forgotAt = 2_000))
        assertFalse(resentProfileOutdated(listOf(stamped), forgotAt = 2_000))
    }
}
