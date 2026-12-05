package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/2026-10-29 2.3 - the transcript survives a round in which a member who is NOT the last
 * speaker passes.
 *
 * The pre-fix wiring handed the per-speaker projection to `generateText`, which is also the list
 * the loop emits and `applyStreamedMessages` writes back through `Conversation.updateCurrentMessages`
 * - a POSITIONAL merge. Dropping one pass marker shifted every later message into the previous
 * node, and the `[Name] ` labels were stored and re-prefixed on the next round.
 *
 * The projection now lives in `buildWireMessages`, so what reaches persistence is the stored list.
 * These tests pin the two properties that make that safe: persisting the stored list is idempotent
 * even with a marker in the middle, and the positional merge really does corrupt the projected
 * shape (which is why it must never be the input).
 */
class RoomTranscriptPersistenceTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val writer = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val coder = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    private fun msg(role: MessageRole, text: String, speaker: Uuid? = null) = UIMessage(
        role = role,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = speaker,
    )

    private fun conversation() = Conversation(
        assistantId = host,
        messageNodes = listOf(
            MessageNode(messages = listOf(msg(MessageRole.USER, "plan the release"))),
            MessageNode(messages = listOf(msg(MessageRole.ASSISTANT, "I'll take planning", host))),
            MessageNode(messages = listOf(RoomPass.marker(writer))),
            MessageNode(messages = listOf(msg(MessageRole.ASSISTANT, "I'll cut the build", coder))),
        ),
        participants = listOf(host, writer, coder),
        roomMode = RoomMode.OPEN_FLOOR,
    )

    @Test
    fun `persisting the stored transcript is idempotent with a pass marker in the middle`() {
        val before = conversation()
        val stored = before.currentMessages

        val after = before.updateCurrentMessages(stored)

        assertEquals("node count must not change", before.messageNodes.size, after.messageNodes.size)
        assertEquals(stored.map { it.id }, after.currentMessages.map { it.id })
        assertEquals(stored.map { it.toText() }, after.currentMessages.map { it.toText() })
        assertTrue(
            "the marker must still own its own node",
            RoomPass.isMarker(after.messageNodes[2].messages.single()),
        )
    }

    @Test
    fun `a new turn appends one node and nothing else moves`() {
        val before = conversation()
        val stored = before.currentMessages + msg(MessageRole.ASSISTANT, "both of you: ship it", host)

        val after = before.updateCurrentMessages(stored)

        assertEquals(before.messageNodes.size + 1, after.messageNodes.size)
        assertEquals("both of you: ship it", after.messageNodes.last().currentMessage.toText())
    }

    @Test
    fun `the positional merge is exactly why the wire view must never be persisted`() {
        // A failed turn's marker: the projection drops it (a pass is now a short note in its place).
        val before = conversation().let { c ->
            c.copy(
                messageNodes = c.messageNodes.map { node ->
                    if (RoomPass.isMarker(node.currentMessage)) MessageNode(messages = listOf(RoomPass.failureMarker(writer))) else node
                },
            )
        }
        val projected = RoomProjection.project(
            messages = before.currentMessages,
            selfId = coder,
            hostId = host,
            names = mapOf(host to "Host", writer to "Writer", coder to "Coder"),
        )

        assertNotEquals(
            "the projection drops the silent turn",
            before.currentMessages.size,
            projected.size,
        )

        // Feeding it to the merge (the pre-fix behaviour) duplicates the last speaker's id across
        // two nodes and writes the `<msg from>` wrapper into storage. If this ever stops being true the
        // comment above is stale - and the wire view may still never be persisted, because the
        // merge would remain lossy in whichever way it changed.
        val corrupted = before.updateCurrentMessages(projected)
        val ids = corrupted.messageNodes.flatMap { node -> node.messages.map { it.id } }
        assertNotEquals("duplicate ids across nodes", ids.size, ids.distinct().size)
        assertTrue(
            "the label is written into storage",
            corrupted.messageNodes.any { it.currentMessage.toText().contains("<msg from=") },
        )
    }
}
