package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Token usage parsing for chat completions. The reply and the stream read usage through the
 * same parser, so the two cannot drift apart.
 */
class ChatCompletionsUsageParsingTest {

    private fun usage(jsonStr: String) = parseChatCompletionsUsage(Json.parseToJsonElement(jsonStr).jsonObject)

    // #1576: cached tokens 按 provider 方言兜底解析
    @Test
    fun `cached tokens fall back across provider dialects`() {
        // OpenAI 官方嵌套格式
        assertEquals(
            12,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_tokens_details":{"cached_tokens":12}}""")?.cachedTokens
        )
        // Moonshot 顶层 cached_tokens
        assertEquals(
            7,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"cached_tokens":7}""")?.cachedTokens
        )
        // DeepSeek 顶层 prompt_cache_hit_tokens
        assertEquals(
            5,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_cache_hit_tokens":5,"prompt_cache_miss_tokens":3}""")?.cachedTokens
        )
        // 嵌套字段优先于顶层兜底
        assertEquals(
            12,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_tokens_details":{"cached_tokens":12},"cached_tokens":7}""")?.cachedTokens
        )
        // 都没有时为 0
        assertEquals(
            0,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}""")?.cachedTokens
        )
    }

    @Test
    fun `the streamed usage chunk reads the same as the reply`() {
        val usageJson = """{"prompt_tokens":40,"completion_tokens":9,"total_tokens":49,""" +
            """"completion_tokens_details":{"reasoning_tokens":4},"prompt_cache_hit_tokens":30,"cost":0.0021}"""

        val streamed = ChatCompletionsStreamDecoder()
            .accept(SseEvent(data = """{"id":"c-leonie","choices":[],"usage":$usageJson}"""))
            .chunks.filterIsInstance<StreamChunk.Usage>().single().usage

        assertEquals(usage(usageJson), streamed)
        assertEquals(30, streamed.cachedTokens)
        assertEquals(4, streamed.reasoningTokens)
        assertEquals(0.0021, streamed.cost ?: 0.0, 1e-9)
    }
}
