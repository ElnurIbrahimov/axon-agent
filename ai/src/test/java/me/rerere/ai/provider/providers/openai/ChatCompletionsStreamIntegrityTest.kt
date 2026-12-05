package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 3.4 / 3.5 - stream integrity of the OpenAI-compatible decoder.
 *
 * 3.4: `[DONE]` (and a clean close) are transport markers, not proof the model finished. A
 * gateway that cuts upstream and closes cleanly used to finalize a half-streamed tool call with
 * whatever arguments were buffered; the executor then ran it. Now the attempt fails, so the
 * retry policy re-requests.
 *
 * 3.5: a dialect that omits BOTH id and index per chunk still names the function - a second
 * parallel call must open its own slot instead of concatenating onto the first.
 */
class ChatCompletionsStreamIntegrityTest {

    private fun event(deltaJson: String, finishReason: String? = null): SseEvent {
        val finish = finishReason?.let { ""","finish_reason":"$it"""" } ?: ""
        return SseEvent(data = """{"id":"c1","model":"m","choices":[{"delta":$deltaJson$finish}]}""")
    }

    private fun toolDelta(name: String, args: String, id: String? = null, index: Int? = null): String {
        val fields = buildList {
            id?.let { add(""""id":"$it"""") }
            index?.let { add(""""index":$it""") }
            add(""""function":{"name":"$name","arguments":"$args"}""")
        }
        return """{"tool_calls":[{${fields.joinToString(",")}}]}"""
    }

    @Test
    fun `a clean close with half-parsed arguments fails the attempt`() {
        val decoder = ChatCompletionsStreamDecoder()
        decoder.accept(event(toolDelta(name = "shell_execute", args = """{\"command\":\"rm -""", id = "t1", index = 0)))

        val failure = runCatching { decoder.accept(SseEvent(data = "[DONE]")) }.exceptionOrNull()
        assertTrue(
            "a cut tool call must fail the attempt, got $failure",
            failure is java.io.IOException,
        )
    }

    @Test
    fun `a clean close with complete arguments still completes`() {
        val decoder = ChatCompletionsStreamDecoder()
        decoder.accept(event(toolDelta(name = "shell_execute", args = """{\"command\":\"ls\"}""", id = "t1", index = 0)))

        val result = decoder.accept(SseEvent(data = "[DONE]"))
        assertTrue("the stream is marked complete", result.completed)
    }

    @Test
    fun `a provider-supplied finish reason is trusted even with odd arguments`() {
        // The model itself decided to stop mid-call; that is a truncation for the turn gate to
        // handle (3.3), not a transport failure to retry.
        val decoder = ChatCompletionsStreamDecoder()
        decoder.accept(event(toolDelta(name = "shell_execute", args = """{\"command\":\""", id = "t1", index = 0), finishReason = "length"))

        val result = runCatching { decoder.accept(SseEvent(data = "[DONE]")) }.exceptionOrNull()
        assertEquals(null, result)
    }

    @Test
    fun `a DeepSeek interruption fails the attempt`() {
        // DeepSeek ends a reply its servers could not finish with insufficient_system_resource or
        // aborted. That is a cut-off, not an answer: the attempt fails so retry or auto-continue
        // picks it up, and a half-streamed tool call never runs.
        for (reason in listOf("insufficient_system_resource", "aborted")) {
            val textDecoder = ChatCompletionsStreamDecoder()
            textDecoder.accept(event("""{"content":"half a sen"}"""))
            textDecoder.accept(event("""{}""", finishReason = reason))
            val textFailure = runCatching { textDecoder.accept(SseEvent(data = "[DONE]")) }.exceptionOrNull()
            assertTrue(
                "a $reason reply must fail the attempt, got $textFailure",
                textFailure is me.rerere.ai.provider.stream.ProviderInterruptedException &&
                    textFailure.message.orEmpty().contains(reason),
            )

            val toolDecoder = ChatCompletionsStreamDecoder()
            toolDecoder.accept(event(toolDelta(name = "shell_execute", args = """{\"command\":\"ls\"}""", id = "t1", index = 0)))
            toolDecoder.accept(event("""{}""", finishReason = reason))
            val toolFailure = runCatching { toolDecoder.onClosed() }.exceptionOrNull()
            assertTrue(
                "a tool call cut by $reason must not be handed on, got $toolFailure",
                toolFailure is me.rerere.ai.provider.stream.ProviderInterruptedException &&
                    toolFailure.message.orEmpty().contains(reason),
            )
        }
    }

    @Test
    fun `an id-less and index-less second tool call opens its own slot`() {
        val decoder = ChatCompletionsStreamDecoder()
        val first = decoder.accept(event(toolDelta(name = "get_time_info", args = """{}""")))
        val second = decoder.accept(event(toolDelta(name = "list_files", args = """{}""")))

        assertTrue(
            "the first call opens a slot named get_time_info",
            toolStarts(first).contains("get_time_info"),
        )
        assertTrue(
            "the second must open its OWN slot named list_files",
            toolStarts(second).contains("list_files"),
        )
    }

    @Test
    fun `an id-less continuation of the same call does not open a slot`() {
        val decoder = ChatCompletionsStreamDecoder()
        decoder.accept(event(toolDelta(name = "get_time_info", args = """{"a"""")))
        val continuation = decoder.accept(event(toolDelta(name = "get_time_info", args = """":1}""")))

        assertTrue(
            "a continuation of the same function must not start a second call",
            toolStarts(continuation).isEmpty(),
        )
    }

    /** Names of the tool calls OPENED by this result (ToolCallStart carries the name). */
    private fun toolStarts(result: me.rerere.ai.provider.stream.DecodeResult): List<String> =
        result.chunks.filterIsInstance<StreamChunk.ToolCallStart>()
            .map { it.toolName }
            .filter { it.isNotBlank() }
}
