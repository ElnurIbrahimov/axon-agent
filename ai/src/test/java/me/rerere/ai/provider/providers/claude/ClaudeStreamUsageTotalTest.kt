package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.json
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Claude reports input tokens in message_start and the final output count in message_delta, and
 * never a total. The decoder computed a total per event, and usage merging keeps the newest
 * non-zero total, so a 1000-in / 500-out reply was recorded as 500 tokens.
 */
class ClaudeStreamUsageTotalTest {

    private fun sse(event: String, payload: JsonObject) = SseEvent(event = event, data = json.encodeToString(payload))

    @Test
    fun `the total covers the prompt from message_start and the output from message_delta`() {
        val decoder = ClaudeStreamDecoder()
        val events = listOf(
            sse("message_start", buildJsonObject {
                put("type", "message_start")
                put("message", buildJsonObject {
                    put("id", "msg_1")
                    put("model", "claude-test")
                    put("usage", buildJsonObject {
                        put("input_tokens", 1000)
                        put("output_tokens", 1)
                    })
                })
            }),
            sse("message_delta", buildJsonObject {
                put("type", "message_delta")
                put("delta", buildJsonObject { put("stop_reason", "end_turn") })
                put("usage", buildJsonObject { put("output_tokens", 500) })
            }),
            sse("message_stop", buildJsonObject { put("type", "message_stop") }),
        )

        val usage = events
            .flatMap { decoder.accept(it).chunks }
            .filterIsInstance<StreamChunk.Usage>()
            .fold(null as TokenUsage?) { acc, chunk -> acc.merge(chunk.usage) }!!

        assertEquals(1000, usage.promptTokens)
        assertEquals(500, usage.completionTokens)
        assertEquals(1500, usage.totalTokens)
    }
}
