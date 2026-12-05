package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.collectFileNames
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Queued follow-ups and mid-task steer notes lived only in memory, so a kill or an app update
 * lost what he had typed while a turn ran. They are now kept per chat in a DataStore and come
 * back held for his Resume when the chat is opened again.
 */
class QueuedInputStoreTest {

    private fun text(s: String) = listOf<UIMessagePart>(UIMessagePart.Text(s))

    @Test
    fun `app-origin items and voice waiters are not kept`() {
        val queue = listOf(
            QueuedMessage(parts = text("typed")),
            QueuedMessage(parts = text("cron run"), appOrigin = "cron"),
            QueuedMessage(parts = text("spoken"), reply = CompletableDeferred()),
            // Group M fix round 2, N2: a group's Telegram message would come back on his Resume as his.
            QueuedMessage(parts = text("from the group"), notPresent = true),
        )

        val input = persistableInput(queue, steer = emptyList(), nowMs = 5L)!!

        assertEquals(1, input.messages.size)
        assertEquals(text("typed"), restoredInput(input).messages.single().parts)
        assertEquals(5L, input.savedAtMs)
    }

    @Test
    fun `a message with a part that no longer decodes is dropped and counted, never sent without it`() {
        val image = JsonInstant.encodeToString(
            UIMessagePart.serializer(),
            UIMessagePart.Image(url = "file:///data/user/0/app/files/upload/photo.png"),
        )
        val input = PersistedChatInput(
            messages = listOf(
                PersistedQueuedMessage(parts = listOf(JsonInstant.encodeToString(UIMessagePart.serializer(), UIMessagePart.Text("see this")), "{\"type\":\"gone\"}")),
                PersistedQueuedMessage(parts = listOf(image)),
            ),
            savedAtMs = 1L,
        )

        val restored = restoredInput(input)

        assertEquals(1, restored.unreadable)
        assertEquals(1, restored.messages.size)
        assertTrue(restored.messages.single().parts.single() is UIMessagePart.Image)
    }

    @Test
    fun `restored messages are marked until Resume`() {
        val input = persistableInput(listOf(QueuedMessage(parts = text("a"))), steer = listOf("note"), nowMs = 1L)!!
        assertTrue(restoredInput(input).messages.all { it.restored })

        val queue = MessageQueue()
        queue.enqueue(text("kept"), restored = true)
        queue.enqueue(text("new"))
        assertTrue("the panel offers Resume", queue.state.value.waitsForResume)
        assertEquals("a held message is passed over", text("new"), queue.takeNext()!!.parts)
        assertNull(queue.takeNext())
        queue.pause()
        queue.resume()
        assertTrue("a plain resume (a send, the auto-continue) does not release it", queue.state.value.messages.single().restored)
        queue.releaseRestored()
        assertFalse(queue.state.value.waitsForResume)
        assertEquals(text("kept"), queue.takeNext()!!.parts)
    }

    @Test
    fun `a sub-agent's report is not kept as if he typed it`() {
        val report = UIMessagePart.SubAgentResult(runId = "r1", label = "research", status = "COMPLETED", result = "done")
        val queue = listOf(QueuedMessage(parts = listOf(report)), QueuedMessage(parts = text("typed")))

        val input = persistableInput(queue, steer = emptyList(), nowMs = 1L)!!

        assertEquals(listOf(text("typed")), restoredInput(input).messages.map { it.parts })
        assertNull(persistableInput(listOf(QueuedMessage(parts = listOf(report))), emptyList(), 1L))
    }

    @Test
    fun `nothing worth keeping is no input`() {
        val queue = listOf(QueuedMessage(parts = text("spoken"), reply = CompletableDeferred()))
        assertNull(persistableInput(queue, steer = emptyList(), nowMs = 1L))
    }

    @Test
    fun `text and an image survive the JSON round trip with their room fields`() {
        val member = Uuid.random()
        val message = Uuid.random()
        val parts = listOf(
            UIMessagePart.Text("look at this"),
            UIMessagePart.Image(url = "file:///data/user/0/app/files/upload/photo.png"),
        )
        val queue = listOf(
            QueuedMessage(
                parts = parts, answer = false, researchDepth = "deep", replyTo = member,
                replyToMessage = message, hearOut = true,
            ),
        )
        val stored = upsertInput(QueuedInputState(), "c1", persistableInput(queue, steer = emptyList(), nowMs = 1L))
        val raw = JsonInstant.encodeToString(QueuedInputState.serializer(), stored)
        val back = JsonInstant.decodeFromString(QueuedInputState.serializer(), raw)

        val restored = restoredInput(back.chats.getValue("c1")).messages.single()
        assertEquals(parts, restored.parts)
        assertEquals(false, restored.answer)
        assertEquals("deep", restored.researchDepth)
        assertEquals(member, restored.replyTo)
        assertEquals(message, restored.replyToMessage)
        assertEquals(true, restored.hearOut)
        assertNull("a restored message has no waiter", restored.reply)
    }

    @Test
    fun `steer notes come back joined into one message after the queue`() {
        val input = persistableInput(listOf(QueuedMessage(parts = text("next"))), steer = listOf("use the CSV", "skip step 3"), nowMs = 1L)!!

        val restored = restoredInput(input).messages

        assertEquals(2, restored.size)
        assertEquals(text("next"), restored[0].parts)
        assertEquals(text("use the CSV\n\nskip step 3"), restored[1].parts)
    }

    @Test
    fun `an empty input removes the entry`() {
        val kept = upsertInput(QueuedInputState(), "c1", persistableInput(listOf(QueuedMessage(parts = text("a"))), emptyList(), 1L))
        assertTrue("c1" in kept.chats)

        assertTrue(upsertInput(kept, "c1", null).chats.isEmpty())
        assertTrue(upsertInput(kept, "c1", PersistedChatInput(savedAtMs = 2L)).chats.isEmpty())
    }

    @Test
    fun `pruning keeps the 50 newest chats`() {
        var state = QueuedInputState()
        for (i in 1..60) {
            state = upsertInput(state, "c$i", PersistedChatInput(steerNotes = listOf("n$i"), savedAtMs = i.toLong()))
        }

        val pruned = pruneInputs(state)

        assertEquals(MAX_QUEUED_INPUT_CHATS, pruned.chats.size)
        assertEquals(50, MAX_QUEUED_INPUT_CHATS)
        assertEquals((11..60).map { "c$it" }.toSet(), pruned.chats.keys)
    }

    @Test
    fun `Files - Clean sees the files a kept queued message names`() {
        val image = UIMessagePart.Image(url = "file:///data/user/0/app/files/upload/queued.png")
        val state = upsertInput(
            QueuedInputState(), "c1",
            persistableInput(listOf(QueuedMessage(parts = listOf(UIMessagePart.Text("x"), image))), emptyList(), 1L),
        )
        val names = HashSet<String>()

        allInputParts(state).forEach { collectFileNames(it, names) }

        assertEquals(setOf("queued.png"), names)
    }
}
