package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C2 - the generation loop hands the provider's chunks on in batches: whatever arrived while the
 * last batch was being handled goes out together, and runs of deltas for one part are joined, so
 * a burst costs one rebuild instead of one per token. Nothing is held back waiting.
 */
class StreamBatchingTest {

    @Test
    fun `chunks that arrive together go out as one batch`() = runTest {
        val out = flow { emit(1); emit(2); emit(3) }.batchedAsArrived().toList()
        assertEquals(listOf(listOf(1, 2, 3)), out)
    }

    @Test
    fun `chunks spaced in time go out one by one, none held back`() = runTest {
        val seenAt = mutableListOf<Pair<Long, List<Int>>>()
        flow {
            emit(1)
            delay(10)
            emit(2)
            delay(10)
            emit(3)
        }.batchedAsArrived().collect { seenAt += testScheduler.currentTime to it }
        assertEquals(listOf(0L to listOf(1), 10L to listOf(2), 20L to listOf(3)), seenAt)
    }

    @Test
    fun `what arrived while the last batch was handled comes as one batch`() = runTest {
        val batches = mutableListOf<List<Int>>()
        flow {
            emit(1)
            delay(5)
            emit(2)
            delay(1)
            emit(3)
            delay(50)
            emit(4)
        }.batchedAsArrived().collect { batch ->
            batches += batch
            // A slow consumer: the rebuild of a long reply.
            if (batch == listOf(1)) delay(20)
        }
        assertEquals(listOf(listOf(1), listOf(2, 3), listOf(4)), batches)
    }

    @Test
    fun `a failure arrives after every chunk delivered before it`() = runTest {
        val batches = mutableListOf<List<Int>>()
        var failure: Throwable? = null
        flow {
            emit(1)
            emit(2)
            throw java.io.IOException("socket closed")
        }.batchedAsArrived()
            .catch { failure = it }
            .collect { batches += it }
        assertEquals(listOf(listOf(1, 2)), batches)
        assertTrue(failure is java.io.IOException)
        assertEquals("socket closed", failure?.message)
    }

    @Test
    fun `a run of text deltas for one part becomes one delta`() {
        val merged = mergeStreamDeltas(
            listOf(
                StreamChunk.TextDelta("t", "Hel"),
                StreamChunk.TextDelta("t", "lo"),
                StreamChunk.TextDelta("t", " world"),
            ),
        )
        assertEquals(listOf(StreamChunk.TextDelta("t", "Hello world")), merged)
    }

    @Test
    fun `deltas of different parts, types or reasoning kinds stay apart and in order`() {
        val chunks = listOf(
            StreamChunk.TextDelta("a", "1"),
            StreamChunk.TextDelta("b", "2"),
            StreamChunk.ReasoningDelta("r", "x"),
            StreamChunk.ReasoningDelta("r", "y", reasoningType = ReasoningType.REASONING_TEXT),
            StreamChunk.ReasoningDelta("r", "z", reasoningType = ReasoningType.SUMMARY_TEXT),
            StreamChunk.TextEnd("a"),
            StreamChunk.TextDelta("a", "3"),
        )
        val merged = mergeStreamDeltas(chunks)
        assertEquals(
            listOf(
                StreamChunk.TextDelta("a", "1"),
                StreamChunk.TextDelta("b", "2"),
                StreamChunk.ReasoningDelta("r", "xy"),
                StreamChunk.ReasoningDelta("r", "z", reasoningType = ReasoningType.SUMMARY_TEXT),
                StreamChunk.TextEnd("a"),
                StreamChunk.TextDelta("a", "3"),
            ),
            merged,
        )
    }

    @Test
    fun `merged deltas build exactly the reply the single chunks build`() {
        val meta1 = buildJsonObject { put("sig", JsonPrimitive("one")) }
        val meta2 = buildJsonObject { put("sig", JsonPrimitive("two")) }
        val chunks = listOf(
            StreamChunk.ReasoningStart("r"),
            StreamChunk.ReasoningDelta("r", "Think"),
            StreamChunk.ReasoningDelta("r", "ing", metadata = meta1),
            StreamChunk.ReasoningDelta("r", "..."),
            StreamChunk.ReasoningEnd("r"),
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "Hello", metadata = meta1),
            StreamChunk.TextDelta("t", ", "),
            StreamChunk.TextDelta("t", "world", metadata = meta2),
            StreamChunk.ToolCallStart("c1", "search"),
            StreamChunk.ToolCallDelta("c1", toolNameDelta = "_web", inputDelta = "{\"q\":"),
            StreamChunk.ToolCallDelta("c1", inputDelta = "\"tok"),
            StreamChunk.ToolCallDelta("c1", inputDelta = "{\"q\":\"tokyo", replace = true),
            StreamChunk.ToolCallDelta("c1", inputDelta = "\"}"),
            StreamChunk.ToolCallEnd("c1"),
            StreamChunk.Finish(finishReason = "tool_calls"),
        )
        val start = listOf(UIMessage.user("q"), UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))

        val oneByOne = StreamChunkHandler().let { handler ->
            chunks.fold(start) { messages, chunk -> handler.handle(messages, chunk) }
        }
        val batched = StreamChunkHandler().let { handler ->
            mergeStreamDeltas(chunks).fold(start) { messages, chunk -> handler.handle(messages, chunk) }
        }

        assertEquals(describe(oneByOne.last()), describe(batched.last()))
        val tool = batched.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("search_web", tool.toolName)
        assertEquals("{\"q\":\"tokyo\"}", tool.input)
        assertEquals("Hello, world", batched.last().parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `fewer chunks reach the handler after merging`() {
        val chunks = List(200) { StreamChunk.TextDelta("t", "w$it ") }
        assertEquals(1, mergeStreamDeltas(chunks).size)
        assertEquals(chunks.joinToString("") { it.text }, (mergeStreamDeltas(chunks).single() as StreamChunk.TextDelta).text)
    }

    /** The reply's parts without the clock-dependent fields. */
    private fun describe(message: UIMessage): List<String> = message.parts.map { part ->
        when (part) {
            is UIMessagePart.Text -> "text:${part.text}|${part.metadata}"
            is UIMessagePart.Reasoning ->
                "reasoning:${part.reasoning}|${part.metadata}|${part.reasoningType}|finished=${part.finishedAt != null}"
            is UIMessagePart.Tool -> "tool:${part.toolCallId}|${part.toolName}|${part.input}|${part.metadata}"
            else -> part.toString()
        }
    }
}
