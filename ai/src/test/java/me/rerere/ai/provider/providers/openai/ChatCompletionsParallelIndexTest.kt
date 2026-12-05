package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Some OpenAI-compatible providers send every parallel tool call at index 0, told apart only by
 * their ids. The decoder kept the first id for an index, so the second call's arguments were
 * appended to the first call: two searches became one call with broken JSON arguments.
 */
class ChatCompletionsParallelIndexTest {

    private fun toolEvent(toolCallJson: String) =
        SseEvent(data = """{"id":"c1","model":"m","choices":[{"delta":{"tool_calls":[$toolCallJson]}}]}""")

    @Test
    fun `a new id on an index that already has one is a new call`() {
        val decoder = ChatCompletionsStreamDecoder()
        val handler = StreamChunkHandler(Model(modelId = "fixture-model"))
        var messages = listOf(UIMessage.user("hotels"))
        listOf(
            toolEvent("""{"index":0,"id":"call_a","function":{"name":"search","arguments":"{\"q\":\"tokyo\"}"}}"""),
            toolEvent("""{"index":0,"id":"call_b","function":{"name":"search","arguments":"{\"q\":"}}"""),
            // An id-less continuation belongs to the call opened last at that index.
            toolEvent("""{"index":0,"function":{"arguments":"\"osaka\"}"}}"""),
        ).forEach { event -> decoder.accept(event).chunks.forEach { messages = handler.handle(messages, it) } }

        val tools = messages.last().parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(listOf("call_a", "call_b"), tools.map { it.toolCallId })
        assertEquals("""{"q":"tokyo"}""", tools[0].input)
        assertEquals("""{"q":"osaka"}""", tools[1].input)
    }
}
