package me.rerere.rikkahub.data.ai.local

import java.time.LocalDate
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.ports.AgentMemory
import me.rerere.ai.agent.ports.MemoryPromptBlock
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.llamacpp.ChatRequestMapper
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The context a chat on the phone carries in its block and on its newest message, and keeps. */
class LocalTurnTest {

    private val today = LocalDate.of(2026, 5, 2)
    private val store = LocalContextStore(today = { today })
    private val chat = Uuid.random()
    private val assistant = Assistant(name = "Mira", enableMemory = true)
    private val key = LocalContextStore.Key(chat, assistant.id)
    private val model = Uuid.random()

    /** 16K on a CPU without a sample: the history may take (11,468 - 2,340) tokens, 36,512 characters. */
    private val budget = LocalPromptBudget.of(contextTokens = 16_384, sample = null, onGpu = false)

    /** Serves "Recalled: <ids>" for the memories it is given, each stamped by its text as served. */
    private val memory = fakeMemory(stamped = true)

    /** The same, for a binding that stamps nothing. */
    private val unstamped = fakeMemory(stamped = false)

    private fun fakeMemory(stamped: Boolean) = object : AgentMemory {
        override fun buildTools(json: Json, assistantId: Uuid, useGlobalMemory: Boolean, conversationId: String?) = emptyList<Tool>()

        override suspend fun prompt(assistantId: Uuid, useGlobalMemory: Boolean, memories: List<MemorySnapshot>, contextTokens: Int?) =
            MemoryPromptBlock()

        override suspend fun sizedPrompt(
            assistantId: Uuid,
            useGlobalMemory: Boolean,
            memories: List<MemorySnapshot>,
            maxChars: Int,
            memoriesOnly: Boolean,
        ): MemoryPromptBlock =
            if (memories.isEmpty()) {
                MemoryPromptBlock()
            } else {
                MemoryPromptBlock(
                    text = "Recalled: " + memories.joinToString(",") { it.id.toString() },
                    usedIds = memories.map { it.id },
                    stamps = if (stamped) memories.associate { it.id to it.content.hashCode() } else emptyMap(),
                )
            }

        override suspend fun markUsed(ids: List<Int>) = Unit
    }

    private fun turn(fresh: Boolean = false) =
        LocalTurn(budget, store, chat, assistant.id, model, emptyList(), "settings", kept = null, freshNotes = fresh)

    private fun memories(vararg ids: Int) = ids.map { MemorySnapshot(id = it, content = "memory $it") }

    private fun keepBlockWith(ids: Set<Int>) = store.keepBlock(
        key,
        LocalContextStore.Block(
            "block", ids, ids.associateWith { "memory $it".hashCode() }, null, null, model, today, emptyList(), "settings", false,
            budget.coldPrefixTokens,
        ),
    )

    private fun carried(ids: Set<Int>) = LocalContextStore.Tail("r", "r", ids, ids.associateWith { "memory $it".hashCode() })

    @Test
    fun `a memory that rode a message the engine no longer holds may ride a new one again`() = runBlocking {
        keepBlockWith(setOf(1))
        // The oldest question carried memory 7 and the next one memory 8; between them a reply
        // longer than the history may take, so the engine no longer holds the oldest question.
        val oldest = UIMessage.user("Which trails are near the lake?")
        val longReply = UIMessage.assistant("x".repeat(40_000))
        val recent = UIMessage.user("And the one with the waterfall?")
        val reply = UIMessage.assistant("That one is 9 km.")
        store.keepTail(key, oldest.id, carried(setOf(7)))
        store.keepTail(key, recent.id, carried(setOf(8)))
        val newest = UIMessage.user("Which trail did we pick?")

        val (text, ids) = turn().tail(
            memory,
            assistant,
            memories(1, 7, 8, 12),
            request = listOf(oldest, longReply, recent, reply, newest),
            extras = "",
            earlierContext = true,
        )

        assertEquals("the block's memory and the recent question's stay out", listOf(7, 12), ids)
        assertEquals("Recalled: 7,12", text)
    }

    @Test
    fun `in a room only the block's memories count as shown`() = runBlocking {
        keepBlockWith(setOf(1))
        val earlier = UIMessage.user("What did Rex say about the budget?")
        store.keepTail(key, earlier.id, carried(setOf(8)))
        val newest = UIMessage.user("And Mira?")

        // A room member's earlier messages go without their context: memory 8 is not in its prompt.
        val (_, ids) = turn().tail(
            memory,
            assistant,
            memories(1, 8),
            request = listOf(earlier, UIMessage.assistant("Rex: cut it."), newest),
            extras = "",
            earlierContext = false,
        )

        assertEquals(listOf(8), ids)
    }

    @Test
    fun `the newest message keeps its memories, and gets new notes while it is the last one or after a reflection`() = runBlocking {
        val question = UIMessage.user("Plan the trip.")

        val (first, firstIds) = turn().tail(memory, assistant, memories(5), listOf(question), extras = "first try", earlierContext = true)
        // The answer regenerated: new notes, same memories.
        val (second, secondIds) = turn().tail(memory, assistant, memories(5, 6), listOf(question), extras = "second try", earlierContext = true)
        // A retry after a reflection goes on after the failed answer, with something new to say.
        val (third, _) = turn(fresh = true).tail(
            memory,
            assistant,
            memories(5, 6),
            listOf(question, UIMessage.assistant("I could not find it.")),
            extras = "## Reflection\nthird try",
            earlierContext = true,
        )

        assertEquals("Recalled: 5\nfirst try", first)
        assertEquals(listOf(5), firstIds)
        assertEquals("Recalled: 5\nsecond try", second)
        assertTrue("nothing newly shown the second time", secondIds.isEmpty())
        assertEquals("Recalled: 5\n## Reflection\nthird try", third)
        assertEquals("a later turn re-sends what was last sent", third, store.tail(key, question.id)?.text)
    }

    @Test
    fun `once the chat goes on after the newest message its context is sent as it was`() = runBlocking {
        val question = UIMessage.user("Plan the trip.")
        turn().tail(memory, assistant, memories(5), listOf(question), extras = "battery: 40%", earlierContext = true)
        val call = UIMessage.assistant("Checking the weather...")

        // The turn picked up after an approval: the engine cached the call after the old notes.
        val (resumed, resumedIds) = turn().tail(memory, assistant, memories(5, 6), listOf(question, call), extras = "battery: 35%", earlierContext = true)
        // A regenerated answer: nothing follows the question any more, so the notes are new.
        val (regenerated, _) = turn().tail(memory, assistant, memories(5, 6), listOf(question), extras = "battery: 30%", earlierContext = true)

        assertEquals("Recalled: 5\nbattery: 40%", resumed)
        assertTrue(resumedIds.isEmpty())
        assertEquals("Recalled: 5\nbattery: 30%", regenerated)
    }

    @Test
    fun `the block keeps the stamps its memories were served with`() = runBlocking {
        turn().buildBlock(memory, assistant, memories(1, 2), stylePrompt = "", recentChatsPrompt = "", maxChars = 2_000)

        assertEquals(setOf(1, 2), store.blockMemoryIds(key))
        assertEquals(
            mapOf(1 to "memory 1".hashCode(), 2 to "memory 2".hashCode()),
            store.keptStamps(key, emptyList()),
        )
    }

    @Test
    fun `a block or a context whose memories came without stamps is not kept`() = runBlocking {
        val question = UIMessage.user("Morning!")
        val turn = turn()

        val (block, blockIds) = turn.buildBlock(unstamped, assistant, memories(1), stylePrompt = "", recentChatsPrompt = "", maxChars = 2_000)
        val (context, contextIds) = turn.tail(unstamped, assistant, memories(1, 2), listOf(question), extras = "", earlierContext = true)

        assertTrue("this turn still sends them: $block", block.contains("Recalled: 1"))
        assertEquals(listOf(1), blockIds)
        assertEquals("Recalled: 2", context)
        assertEquals(listOf(2), contextIds)
        assertTrue("the next turn builds the block again", store.blockMemoryIds(key).isEmpty())
        assertNull("the message goes without it later", store.tail(key, question.id))
    }

    @Test
    fun `the block gives way to the date when there is no room for the rest`() = runBlocking {
        val (block, ids) = turn().buildBlock(
            memory,
            assistant,
            memories(1),
            stylePrompt = "\n**Communication style**\nMirror the user's own habits: keep replies tight.\n",
            recentChatsPrompt = "Recent chats: the trip to Gabala.",
            maxChars = 0,
        )

        assertTrue(block, block.startsWith("Today is "))
        assertFalse(block.contains("Communication style"))
        assertTrue(ids.isEmpty())
    }

    @Test
    fun `an earlier message is re-sent exactly as it was last sent`() = runBlocking {
        val question = UIMessage.user("Plan the trip.")
        turn().tail(memory, assistant, memories(5), listOf(question), extras = "battery: 40%", earlierContext = true)
        val next = UIMessage.user("And the packing list?")

        val request = turn().attach(listOf(question, UIMessage.assistant("Day one..."), next), block = "block", earlierContext = true)

        val resent = request.first { it.id == question.id }.toText()
        assertTrue(resent, resent.startsWith("<context>\nRecalled: 5\nbattery: 40%\n</context>\n\n"))
        assertFalse("the newest gets its own through the wire builder", request.last().toText().contains("<context>"))
    }

    @Test
    fun `the block's part is marked to lead llama cpp's first user message, except in a room`() {
        val system = UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("Be kind.")))
        val history = listOf(system, UIMessage.user("Plan the trip."))
        fun blockPart(request: List<UIMessage>) = request.first().parts.last() as UIMessagePart.Text
        fun marked(part: UIMessagePart.Text) = part.metadata?.containsKey(ChatRequestMapper.LEADS_FIRST_USER_MESSAGE) == true

        val chat = blockPart(turn().attach(history, block = "block", earlierContext = true, leadsFirstUser = true))
        assertEquals("the same text in the system message", "\n\n<context>\nblock\n</context>", chat.text)
        assertTrue(marked(chat))
        assertTrue(marked(blockPart(turn().attach(history.drop(1), block = "block", earlierContext = true, leadsFirstUser = true))))
        assertFalse("a room member's stays in the system text", marked(blockPart(turn().attach(history, block = "block", earlierContext = false))))
    }
}
