package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.json
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Ten-lens 2026-10-13 (L02-02) - a thinking signature split across several signature_delta
 * events must be persisted whole; replacing kept only the last fragment and the replay of a
 * truncated signature 400s on the next tool turn.
 */
class ClaudeThinkingSignatureAccumulationTest {

    private fun signatureOf(metadata: JsonObject?): String? =
        metadata?.let { json.decodeFromJsonElement<ClaudeReasoningMetadata>(it) }?.signature

    @Test
    fun `split signature deltas append instead of replacing`() {
        val decoder = ClaudeStreamDecoder()
        decoder.accept(
            SseEvent(
                event = "content_block_start",
                data = """{"type":"content_block_start","index":0,"content_block":{"type":"thinking"}}""",
            )
        )
        val first = decoder.accept(
            SseEvent(
                event = "content_block_delta",
                data = """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"AbC"}}""",
            )
        )
        val second = decoder.accept(
            SseEvent(
                event = "content_block_delta",
                data = """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"XyZ"}}""",
            )
        )
        val stop = decoder.accept(
            SseEvent(
                event = "content_block_stop",
                data = """{"type":"content_block_stop","index":0}""",
            )
        )

        val firstDelta = first.chunks.filterIsInstance<StreamChunk.ReasoningDelta>().single()
        assertEquals("AbC", signatureOf(firstDelta.metadata))
        val secondDelta = second.chunks.filterIsInstance<StreamChunk.ReasoningDelta>().single()
        assertEquals("AbCXyZ", signatureOf(secondDelta.metadata))
        val end = stop.chunks.filterIsInstance<StreamChunk.ReasoningEnd>().single()
        assertEquals("AbCXyZ", signatureOf(end.metadata))
    }
}
