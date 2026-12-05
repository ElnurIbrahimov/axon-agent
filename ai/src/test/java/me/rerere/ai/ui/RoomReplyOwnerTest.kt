package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.util.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Rooms: several agents share one transcript, so "the last message is an assistant message" does
 * not mean "it is mine". A second agent's reply used to stream into the first agent's bubble.
 */
class RoomReplyOwnerTest {

    private val model = Model(modelId = "test-model")
    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")

    private fun peerReply(text: String) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = marianne)

    private fun stream(start: List<UIMessage>, handler: StreamChunkHandler, text: String): List<UIMessage> {
        var messages = start
        messages = handler.handle(messages, StreamChunk.TextStart("t"))
        messages = handler.handle(messages, StreamChunk.TextDelta("t", text))
        return handler.handle(messages, StreamChunk.TextEnd("t"))
    }

    @Test
    fun `a member's reply starts its own message after a peer's`() {
        val start = listOf(UIMessage.user("hotels?"), peerReply("Riviera."))
        val out = stream(start, StreamChunkHandler(model, replyOwner = ReplyOwner(rex, untaggedIsMine = false)), "Too pricey.")

        assertEquals(3, out.size)
        assertEquals("Riviera.", out[1].toText())
        assertEquals("Too pricey.", out[2].toText())
        assertEquals(rex, out[2].speakerId)
    }

    @Test
    fun `a fresh wake does not write into its own earlier reply`() {
        val mine = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Earlier.")), speakerId = rex)
        val start = listOf(UIMessage.user("hi"), mine)
        val owner = ReplyOwner(rex, untaggedIsMine = false, sealed = setOf(mine.id))
        val out = stream(start, StreamChunkHandler(model, replyOwner = owner), "New.")
        assertEquals(3, out.size)
    }

    @Test
    fun `a resume keeps writing into its own reply`() {
        val mine = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Step one.")), speakerId = rex)
        val out = stream(listOf(UIMessage.user("go"), mine), StreamChunkHandler(model, replyOwner = ReplyOwner(rex, false)), " Two.")
        assertEquals(2, out.size)
        assertTrue(out[1].toText().contains("Two."))
    }

    @Test
    fun `a one-to-one stream still extends the trailing reply`() {
        val untagged = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Part.")))
        val out = stream(listOf(UIMessage.user("go"), untagged), StreamChunkHandler(model), " More.")
        assertEquals(2, out.size)
    }

    @Test
    fun `the non-streaming merge follows the same rule`() {
        val result = TextGenerationResult(
            id = "r",
            model = "m",
            message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Mine."))),
            usage = TokenUsage(totalTokens = 3),
        )
        val out = listOf(UIMessage.user("q"), peerReply("Theirs."))
            .handleTextGenerationResult(result, model, ReplyOwner(rex, untaggedIsMine = false))
        assertEquals(3, out.size)
        assertEquals(rex, out[2].speakerId)
        assertEquals("Theirs.", out[1].toText())
    }

    @Test
    fun `an annotation from a newer build is skipped, not fatal`() {
        val raw = """
            {"role":"assistant","parts":[{"type":"text","text":"hi"}],
             "annotations":[{"type":"from_the_future","x":1},{"type":"room_turn","reason":"handoff","addressedBy":"a"}]}
        """.trimIndent()
        val message = json.decodeFromString(UIMessage.serializer(), raw)
        assertEquals(listOf(UIMessageAnnotation.RoomTurn("handoff", "a")), message.annotations)
    }
}
