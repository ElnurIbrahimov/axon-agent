package me.rerere.rikkahub.data.ai.local

import java.time.LocalDate
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The context block a chat on the phone keeps at the head of its prompt: kept while it still holds,
 * built again when the prompt is read from the start anyway or no longer says what it should.
 */
class LocalContextStoreTest {

    private var today = LocalDate.of(2026, 3, 14)
    private val store = LocalContextStore(today = { today })
    private val engine = "llama.cpp"
    private val chat = Uuid.random()
    private val mira = Uuid.random()
    private val rex = Uuid.random()
    private val model = Uuid.random()
    private val u1 = Uuid.random()
    private val a1 = Uuid.random()
    private val u2 = Uuid.random()
    private val a2 = Uuid.random()
    private val u3 = Uuid.random()

    private fun begin(
        assistant: Uuid = mira,
        history: List<Uuid>,
        conversation: Uuid? = chat,
        modelId: Uuid = model,
        settings: String = MEMORY_ON,
        measured: Boolean = false,
        prefixTokens: Int = PREFIX,
        engineName: String = engine,
    ) = store.begin(engineName, conversation, assistant, modelId, history, settings, measured, prefixTokens)

    private fun keep(
        assistant: Uuid,
        history: List<Uuid>,
        text: String = "block of $assistant",
        ids: Set<Int> = setOf(1, 2),
        settings: String = MEMORY_ON,
        measured: Boolean = false,
        prefixTokens: Int = PREFIX,
    ) = store.keepBlock(
        LocalContextStore.Key(chat, assistant),
        LocalContextStore.Block(
            text = text,
            memoryIds = ids,
            stamps = ids.associateWith { it * 10 },
            toolNames = listOf("get_time_info"),
            availableTools = setOf("get_time_info"),
            modelId = model,
            day = today,
            historyIds = history,
            settings = settings,
            measured = measured,
            prefixTokens = prefixTokens,
        ),
    )

    private fun tail(text: String, ids: Set<Int>) = LocalContextStore.Tail(text, text, ids, ids.associateWith { it * 10 })

    @Test
    fun `the block stays while the chat goes on`() {
        assertNull("a new chat builds its block", begin(history = listOf(u1)))
        keep(mira, listOf(u1))

        val second = begin(history = listOf(u1, a1, u2))
        val third = begin(history = listOf(u1, a1, u2, a2, u3))

        assertEquals("block of $mira", second?.text)
        assertEquals("block of $mira", third?.text)
        assertEquals(listOf("get_time_info"), third?.toolNames)
    }

    @Test
    fun `a new day builds it again`() {
        begin(history = listOf(u1))
        keep(mira, listOf(u1))

        today = today.plusDays(1)

        assertNull(begin(history = listOf(u1, a1, u2)))
    }

    @Test
    fun `a compaction builds it again`() {
        begin(history = listOf(u1, a1, u2))
        keep(mira, listOf(u1, a1, u2))
        val summary = Uuid.random()

        assertNull(begin(history = listOf(summary, a2, u3)))
    }

    @Test
    fun `other settings build it again, so a block with memories never outlives the memory switch`() {
        begin(history = listOf(u1))
        keep(mira, listOf(u1))

        assertNull("memory turned off", begin(history = listOf(u1, a1, u2), settings = MEMORY_OFF))
        keep(mira, listOf(u1, a1, u2), ids = emptySet(), settings = MEMORY_OFF)
        assertNull("someone else's turn", begin(history = listOf(u1, a1, u2, a2, u3), settings = OTHERS_TURN))
    }

    @Test
    fun `the first measured speed that resizes the prefix builds it again once, later ones do not`() {
        begin(history = listOf(u1))
        keep(mira, listOf(u1), measured = false, prefixTokens = 2_340)
        assertNotNull("no speed yet", begin(history = listOf(u1, a1, u2), measured = false, prefixTokens = 2_340))

        assertNull("the first sample made the prefix bigger", begin(history = listOf(u1, a1, u2), measured = true, prefixTokens = 3_721))
        keep(mira, listOf(u1, a1, u2), measured = true, prefixTokens = 3_721)

        assertNotNull("a later sample changes nothing", begin(history = listOf(u1, a1, u2, a2, u3), measured = true, prefixTokens = 2_000))
    }

    @Test
    fun `a first measured speed that leaves the prefix as it was keeps the block`() {
        begin(history = listOf(u1))
        // The context caps the prefix at 1,673 tokens whatever the speed.
        keep(mira, listOf(u1), measured = false, prefixTokens = 1_673)

        assertNotNull("same shares, same block", begin(history = listOf(u1, a1, u2), measured = true, prefixTokens = 1_673))
        assertNotNull("measured now: a later sample changes nothing", begin(history = listOf(u1, a1, u2, a2, u3), measured = true, prefixTokens = 1_200))
    }

    @Test
    fun `the same tools ranked over a new set stay with the block`() {
        begin(history = listOf(u1))
        keep(mira, listOf(u1))
        store.keepTools(LocalContextStore.Key(chat, mira), listOf("get_time_info"), setOf("get_time_info", "summarize_library"))

        val next = begin(history = listOf(u1, a1, u2))

        assertEquals("block of $mira", next?.text)
        assertEquals(listOf("get_time_info"), next?.toolNames)
        assertEquals(setOf("get_time_info", "summarize_library"), next?.availableTools)
    }

    @Test
    fun `another assistant or model on the engine builds it again`() {
        begin(history = listOf(u1))
        keep(mira, listOf(u1))
        // The chat switched to Rex for a turn: the engine read Rex's prompt.
        assertNull(begin(assistant = rex, history = listOf(u1, a1, u2)))

        assertNull("back to Mira: her prompt is read again", begin(history = listOf(u1, a1, u2, a2, u3)))
        keep(mira, listOf(u1, a1, u2, a2, u3))
        assertNull("another model", begin(history = listOf(u1, a1, u2, a2, u3), modelId = Uuid.random()))
    }

    @Test
    fun `another chat on the same engine builds it again, one on another engine does not`() {
        begin(history = listOf(u1))
        keep(mira, listOf(u1))
        begin(history = listOf(Uuid.random()), conversation = Uuid.random(), modelId = Uuid.random(), engineName = "LiteRT")

        assertNotNull(begin(history = listOf(u1, a1, u2)))

        begin(history = listOf(Uuid.random()), conversation = Uuid.random())
        assertNull(begin(history = listOf(u1, a1, u2, a2, u3)))
    }

    @Test
    fun `room members never share a block or recalled memories`() {
        val miraKey = LocalContextStore.Key(chat, mira)
        val rexKey = LocalContextStore.Key(chat, rex)
        begin(history = listOf(u1))
        keep(mira, listOf(u1), text = "Mira's own memories", ids = setOf(1))
        store.keepTail(miraKey, u1, tail("Mira recalls 7", setOf(7)))

        assertNull("Rex has no block of his own yet", begin(assistant = rex, history = listOf(u1)))
        keep(rex, listOf(u1), text = "Rex's own memories", ids = setOf(40))

        assertNull("Mira's context never rides Rex's message", store.tail(rexKey, u1))
        assertEquals(setOf(40), store.blockMemoryIds(rexKey) + store.tailMemoryIds(rexKey, listOf(u1)))
        assertEquals(setOf(1, 7), store.blockMemoryIds(miraKey) + store.tailMemoryIds(miraKey, listOf(u1)))
    }

    @Test
    fun `a rebuilt block drops the context its messages carried`() {
        val key = LocalContextStore.Key(chat, mira)
        begin(history = listOf(u1))
        keep(mira, listOf(u1))
        store.keepTail(key, u1, tail("recall", setOf(5)))
        assertEquals("recall", store.tail(key, u1)?.text)

        today = today.plusDays(1)
        assertNull(begin(history = listOf(u1, a1, u2)))

        assertNull(store.tail(key, u1))
        assertEquals(emptySet<Int>(), store.blockMemoryIds(key) + store.tailMemoryIds(key, listOf(u1)))
    }

    @Test
    fun `the kept stamps are the block's and those of the messages the request holds`() {
        val key = LocalContextStore.Key(chat, mira)
        begin(history = listOf(u1))
        keep(mira, listOf(u1), ids = setOf(1, 2))
        store.keepTail(key, u1, tail("recall on u1", setOf(5)))
        store.keepTail(key, u2, tail("recall on u2", setOf(6)))

        assertEquals(mapOf(1 to 10, 2 to 20, 5 to 50), store.keptStamps(key, listOf(u1, a1)))
        assertEquals(mapOf(1 to 10, 2 to 20, 5 to 50, 6 to 60), store.keptStamps(key, listOf(u1, a1, u2)))

        store.drop(key)
        assertEquals(emptyMap<Int, Int>(), store.keptStamps(key, listOf(u1, a1, u2)))
        assertNull(begin(history = listOf(u1, a1, u2)))
    }

    @Test
    fun `the least recently used chats and messages go first`() {
        val chats = (0..LocalContextStore.MAX_CHATS).map { Uuid.random() }
        chats.forEach { id ->
            store.keepBlock(
                LocalContextStore.Key(id, mira),
                LocalContextStore.Block("b", setOf(1), emptyMap(), null, null, model, today, listOf(u1), MEMORY_ON, false, PREFIX),
            )
        }
        assertTrue("the oldest chat went", store.blockMemoryIds(LocalContextStore.Key(chats.first(), mira)).isEmpty())
        assertEquals("the newest stays", setOf(1), store.blockMemoryIds(LocalContextStore.Key(chats.last(), mira)))
        val key = LocalContextStore.Key(chats.last(), mira)
        val messages = (0..LocalContextStore.MAX_TAILS).map { Uuid.random() }
        messages.forEachIndexed { index, id -> store.keepTail(key, id, tail("t$index", setOf(index))) }

        assertNull("the oldest message's context went", store.tail(key, messages.first()))
        assertEquals("t${LocalContextStore.MAX_TAILS}", store.tail(key, messages.last())?.text)
    }

    @Test
    fun `without a conversation nothing is kept`() {
        assertNull(begin(history = listOf(u1), conversation = null))
        assertNull(begin(history = listOf(u1, a1, u2), conversation = null))
    }

    @Test
    fun `the history goes on when old messages drop off the front or the newest is redone`() {
        assertTrue("a reply and a new question", continuesHistory(listOf(u1), listOf(u1, a1, u2)))
        assertTrue("a message limit dropped the oldest", continuesHistory(listOf(u1, a1, u2), listOf(a1, u2, a2, u3)))
        assertTrue("the answer regenerated", continuesHistory(listOf(u1, a1, u2), listOf(u1, a1, u2)))
        assertTrue("the last question edited", continuesHistory(listOf(u1, a1, u2), listOf(u1, a1, Uuid.random())))
        assertTrue("nothing to compare with", continuesHistory(emptyList(), listOf(u1)))
    }

    @Test
    fun `the history breaks when something earlier changed`() {
        assertFalse("a summary replaced the start", continuesHistory(listOf(u1, a1, u2), listOf(Uuid.random(), u2, a2)))
        assertFalse("an earlier answer corrected", continuesHistory(listOf(u1, a1, u2), listOf(u1, Uuid.random(), u2, a2)))
        assertFalse("a message deleted in between", continuesHistory(listOf(u1, a1, u2), listOf(u1, u2)))
        assertFalse("nothing of it is left", continuesHistory(listOf(u1, a1), listOf(Uuid.random(), Uuid.random())))
    }

    private companion object {
        const val MEMORY_ON = "true|true|true|false|"
        const val MEMORY_OFF = "false|true|true|false|"
        const val OTHERS_TURN = "false|true|false|true|"

        /** A CPU's cold prefix at 16K without a sample. */
        const val PREFIX = 2_340
    }
}
