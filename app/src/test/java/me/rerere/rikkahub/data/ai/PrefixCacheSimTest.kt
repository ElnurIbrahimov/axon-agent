package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.selfmodel.Lesson
import me.rerere.rikkahub.data.ai.memory.selfmodel.renderSelfModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D28 measure-first: how much of each request a prefix cache could reuse, for where the volatile
 * context block sits. A scripted chat of 5 turns with 2-3 tool calls each is sent request by
 * request; each request is compared with the one before it, and the shared leading text is what
 * DeepSeek, OpenAI or Anthropic could serve from cache. Free: no model is called. The tools array
 * goes out before everything else, so it leads the serialized request.
 *
 * L0 (today): the block leads the newest user message, so it moves every turn.
 * L2 (candidate): the block rides a synthetic user message at the very end, never stored.
 * L3 (SOTA program F4): each user message keeps the block it was first sent with; a new turn's
 * block carries only what changed (new memories, the date).
 *
 * Result (2026-11-09): L0 already serves about 80-87% of each request from cache; L2 gains 3-8
 * points where tool outputs are large and loses 4 where they are small. No shape clears the bar
 * (input cost down 20% and 15 more points cached), so the layout stays and no paid run was made.
 *
 * The SOTA program adds two reports: what one change of the tools array costs a session (tool
 * search activations, F5), and rolling vs batched screenshot ageing on a screen task (E3).
 *
 * Result (2026-11-19, tools array leading every request):
 * - L3 vs L0: cost 24.7 -> 18.7%, 20.3 -> 16.9%, 28.1 -> 20.0% (17-29% cheaper input) but only
 *   +4 to +9 points cached, so it does not clear the bar either: F4 is not built.
 * - Each tools-array change: about +2.5 cost points per session (0 / 1 / 2 / 5 changes:
 *   24.7 / 27.1 / 31.7 / 41.5%), so F5 keeps the array still.
 * - Screen task, 15 screenshots: rolling keep-2 ageing bills 208k, batched (keep 2, elide 4 at a
 *   time) 165k (-21%), never eliding 192k: E3 ages in batches.
 */
class PrefixCacheSimTest {

    private fun text(n: Int, seed: String) = (seed + " ").repeat(n / (seed.length + 1) + 1).take(n)

    private data class Request(val stored: List<UIMessage>, val block: String, val turn: Int)

    /** The stored chat as it stands before each model call, with that call's context block. */
    private fun script(systemChars: Int, toolChars: Int): List<Request> {
        val requests = mutableListOf<Request>()
        val stored = mutableListOf(UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(text(systemChars, "system")))))
        for (turn in 1..5) {
            // Memories recalled for this turn and the date: the block changes every turn.
            val block = text(2_400, "memory-of-turn-$turn")
            stored += UIMessage.user(text(200, "question-$turn"))
            requests += Request(stored.toList(), block, turn)
            val calls = if (turn % 2 == 0) 3 else 2
            val toolParts = mutableListOf<UIMessagePart>()
            for (call in 1..calls) {
                toolParts += UIMessagePart.Tool(
                    toolCallId = "t$turn-$call",
                    toolName = "search_web",
                    input = """{"query":"q$turn-$call"}""",
                    output = listOf(UIMessagePart.Text(text(toolChars, "result-$turn-$call"))),
                )
                val partial = stored.toList() + UIMessage(role = MessageRole.ASSISTANT, parts = toolParts.toList())
                requests += Request(partial, block, turn)
            }
            stored += UIMessage(role = MessageRole.ASSISTANT, parts = toolParts + UIMessagePart.Text(text(1_200, "answer-$turn")))
        }
        return requests
    }

    private fun serialize(messages: List<UIMessage>, tools: String = TOOLS): String = "TOOLS:$tools\n" + messages.joinToString("\n") { m ->
        m.role.name + ":" + m.parts.joinToString("|") { p ->
            when (p) {
                is UIMessagePart.Text -> p.text
                is UIMessagePart.Tool -> p.toolName + p.input + p.output.joinToString { (it as? UIMessagePart.Text)?.text.orEmpty() }
                else -> ""
            }
        }
    }

    private fun l0(r: Request) = buildWireMessages(r.stored, r.block)

    private fun l2(r: Request) =
        r.stored + UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("<context>\n${r.block}\n</context>")), isSynthetic = true)

    /** L3: every user message carries the block it was first sent with; later blocks are deltas. */
    private fun l3(r: Request): List<UIMessage> {
        var userIndex = 0
        return r.stored.map { m ->
            if (m.role != MessageRole.USER) return@map m
            userIndex++
            val block = if (userIndex == 1) text(2_400, "memory-of-turn-1") else text(DELTA_BLOCK_CHARS, "memory-delta-of-turn-$userIndex")
            m.copy(parts = listOf(UIMessagePart.Text("<context>\n$block\n</context>\n\n")) + m.parts)
        }
    }

    private data class Share(val cachedChars: Long, val totalChars: Long) {
        val share get() = cachedChars.toDouble() / totalChars
        /** Input cost relative to no cache, with a cache hit at a tenth of the price (DeepSeek). */
        val relativeCost get() = ((totalChars - cachedChars) + cachedChars * 0.1) / totalChars
    }

    private fun measureWire(wires: List<String>): Share {
        var previous = ""
        var cached = 0L
        var total = 0L
        for (wire in wires) {
            cached += wire.commonPrefixWith(previous).length
            total += wire.length
            previous = wire
        }
        return Share(cached, total)
    }

    private fun measure(layout: (Request) -> List<UIMessage>, systemChars: Int, toolChars: Int): Share =
        measureWire(script(systemChars, toolChars).map { serialize(layout(it)) })

    private fun clearsBar(candidate: Share, today: Share) =
        candidate.relativeCost <= today.relativeCost * 0.8 && candidate.share - today.share >= 0.15

    @Test
    fun `report the reusable prefix per layout`() {
        // (system prompt, one tool output) in characters: a typical chat, light tools, heavy tools.
        listOf(12_000 to 6_000, 12_000 to 1_000, 4_000 to 20_000).forEach { (system, tool) ->
            val l0 = measure(::l0, system, tool)
            val l2 = measure(::l2, system, tool)
            val l3 = measure(::l3, system, tool)
            println(
                "PREFIX-CACHE-SIM system=$system tool=$tool | L0 cached=%.1f%% cost=%.1f%% | L2 cached=%.1f%% cost=%.1f%% | L3 cached=%.1f%% cost=%.1f%% clearsBar=%s".format(
                    l0.share * 100, l0.relativeCost * 100, l2.share * 100, l2.relativeCost * 100,
                    l3.share * 100, l3.relativeCost * 100, clearsBar(l3, l0),
                ),
            )
            // The switch bar: input cost down by a fifth AND 15 more points served from cache.
            // Measured 2026-11-09, no shape clears it, so the block stays where it is (L0).
            org.junit.Assert.assertFalse("L2 clears the switch bar for system=$system tool=$tool: revisit D28", clearsBar(l2, l0))
        }
    }

    @Test
    fun `report what one change of the tools array costs`() {
        // Same chat, the tools array changing at [changes] request indexes (a tool_search
        // activation landing mid-array, an eviction, a restart that forgets activations).
        val requests = script(12_000, 6_000)
        val costs = listOf(emptyList(), listOf(4), listOf(4, 9), listOf(2, 4, 7, 9, 12)).map { changes ->
            var version = 0
            val wires = requests.mapIndexed { i, r ->
                if (i in changes) version++
                serialize(l0(r), tools = TOOLS + "activated-v$version")
            }
            val share = measureWire(wires)
            println("TOOLS-CHURN-SIM changes=${changes.size} cached=%.1f%% cost=%.1f%%".format(share.share * 100, share.relativeCost * 100))
            share.relativeCost
        }
        // What F5 rests on: the array leads every request, so each change makes the next request
        // a full miss and every further change costs more (measured 2026-11-19: about +2.5 points).
        assertTrue("each tools-array change must cost more input: $costs", costs.zipWithNext().all { (fewer, more) -> more > fewer })
    }

    @Test
    fun `report rolling vs batched screenshot ageing on a screen task`() {
        val steps = 15
        val image = text(6_000, "IMAGE-BYTES")
        fun wires(keepLast: Int, batch: Int): List<String> {
            var elided = 0
            return (1..steps).map { step ->
                // Rolling (batch = 1) elides the oldest beyond keepLast every step; batched waits
                // until keepLast + batch images pile up and then elides a whole block.
                val pending = step - elided
                if (pending > keepLast + batch - 1) elided = step - keepLast
                val parts = (1..step).joinToString("|") { s -> if (s <= elided) "tap$s [image elided]" else "tap$s $image" }
                "TOOLS:$TOOLS\nSYSTEM:${text(8_000, "system")}\nUSER:open settings\nASSISTANT:$parts"
            }
        }
        val bills = listOf("rolling keep 2" to (2 to 1), "batched keep 2 per 4" to (2 to 4), "never elide" to (steps to 1)).associate { (name, rule) ->
            val all = wires(rule.first, rule.second)
            val share = measureWire(all)
            // Strategies send different totals, so compare the absolute bill too (cached chars at 0.1).
            val bill = (share.totalChars - share.cachedChars) + share.cachedChars * 0.1
            println("SCREENSHOT-AGEING-SIM $name cached=%.1f%% cost=%.1f%% bill=%.0fk".format(share.share * 100, share.relativeCost * 100, bill / 1000))
            name to bill
        }
        // What E3 rests on: ageing in batches bills less than ageing every step and less than never
        // ageing (measured 2026-11-19: 165k against 208k and 192k).
        val batched = bills.getValue("batched keep 2 per 4")
        assertTrue("batched ageing must bill least: $bills", bills.all { (name, bill) -> name == "batched keep 2 per 4" || batched < bill })
    }

    /**
     * Memory plan 4.2 - the self-model closes the stable system prefix. Rendered afresh from the
     * same inputs every turn it leaves that prefix byte-identical; the night it is rebuilt (one
     * more event behind a lesson) costs one miss, and the turns after it hit again.
     */
    @Test
    fun `the self-model keeps the stable prefix identical across 20 turns and a daily change is one miss`() {
        val builder = SystemPromptBuilder()
        val habits = listOf("In research chats the user keeps the shorter reply (8 of 10, Sep–Nov).")
        fun lessons(count: Int) = listOf(Lesson("l1", "When he asks for code, he wants the whole file.", count, listOf("regen"), 0L))
        val weak = listOf("people")
        val system = text(12_000, "system")

        /** (stable half, serialized wire request) for [turn] of a chat. */
        fun request(turn: Int, selfModel: String): Pair<String, String> {
            val (stable, volatile) = builder.buildSections(
                assistantPrompt = system,
                memoryPrompt = text(2_400, "memory-of-turn-$turn"),
                toolPrompts = listOf("tool docs"),
                selfModelPrompt = selfModel,
            )
            val history = buildList {
                add(UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(stable))))
                for (past in 1 until turn) {
                    add(UIMessage.user(text(200, "question-$past")))
                    add(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text(1_200, "answer-$past")))))
                }
                add(UIMessage.user(text(200, "question-$turn")))
            }
            return stable to serialize(buildWireMessages(history, volatile))
        }

        // One day: rendered every turn from the same inputs.
        val day = (1..20).map { turn -> request(turn, renderSelfModel(habits, lessons(4), weak)) }
        assertEquals("the stable prefix never changes within a day", 1, day.map { it.first }.distinct().size)
        assertTrue(day.first().first.endsWith(renderSelfModel(habits, lessons(4), weak)))

        // 20 turns across the night it is rebuilt.
        val acrossNight = (1..20).map { turn -> request(turn, renderSelfModel(habits, lessons(if (turn <= 10) 4 else 5), weak)) }
        val misses = acrossNight.zipWithNext().count { (before, after) ->
            after.second.commonPrefixWith(before.second).length < "TOOLS:$TOOLS\nSYSTEM:${after.first}".length
        }
        assertEquals("a daily change costs one miss", 1, misses)
        val share = measureWire(acrossNight.map { it.second })
        println("SELF-MODEL-SIM 20 turns, one rebuild: cached=%.1f%% cost=%.1f%%".format(share.share * 100, share.relativeCost * 100))
    }

    private companion object {
        /** Tool schemas sent with every request (rough size of the core set plus tool_search). */
        val TOOLS = "x".repeat(8_000)
        const val DELTA_BLOCK_CHARS = 600
    }
}
