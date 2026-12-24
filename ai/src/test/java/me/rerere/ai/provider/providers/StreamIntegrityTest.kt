package me.rerere.ai.provider.providers

import java.io.File
import me.rerere.ai.provider.providers.claude.ClaudeStreamDecoder
import me.rerere.ai.provider.providers.google.GoogleStreamDecoder
import me.rerere.ai.provider.providers.openai.ChatCompletionsStreamDecoder
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.provider.stream.SseEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The decoders that did not trim `[DONE]`, a decoder protocol error that must not pass for "one
 * bad line", and the decoder lock of the shared stream transport. How the transport treats an
 * undecodable line and any other decoder failure is covered through every provider's streamText
 * in SseTransportContractTest.
 */
class StreamIntegrityTest {

    @Test
    fun `a padded DONE sentinel closes every protocol`() {
        val padded = SseEvent(data = "[DONE] ")

        assertTrue(ClaudeStreamDecoder().accept(padded).completed)
        assertTrue(GoogleStreamDecoder(responseId = "r", model = "gemini").accept(padded).completed)
        assertTrue(ResponseApiStreamDecoder().accept(padded).completed)
        assertTrue(ChatCompletionsStreamDecoder().accept(padded).completed)
    }

    @Test
    fun `an unknown role is a protocol error, not an undecodable line`() {
        // A gateway that echoes a role outside the enum ("model", "developer", "function")
        // used to be skipped by the transport's Throwable branch; the reply then finished as
        // a truncated success. The decoder must keep raising, and the transport must close.
        val decoder = ChatCompletionsStreamDecoder()
        val event = SseEvent(
            data = """{"choices":[{"delta":{"role":"model","content":"hello"}}]}""",
        )
        val thrown = assertThrows(IllegalArgumentException::class.java) { decoder.accept(event) }
        assertEquals(true, thrown.message?.contains("model", ignoreCase = true))
    }

    /**
     * A source pin, because the race lives between two threads handing over the decoder lock
     * inside the shared stream transport, where a test cannot reach the decoder or pause a
     * thread. A DeepSeek interruption thrown under the lock was closed with only after the lock
     * was released, so the grace, onClosed or a [DONE] could take it, find the decoder finished
     * and close the flow as a success first. Every accept/onClosed must close the flow before
     * letting go. The three places that finish a reply share closeFinished(), read here as if its
     * body stood in each of them.
     */
    @Test
    fun `the stream transport closes the flow before it lets go of the decoder lock`() {
        val written = File("src/main/java/me/rerere/ai/provider/stream/SseChunkFlow.kt").readText()
            .replace("\r\n", "\n")
            .lines().joinToString("\n") { it.substringBefore("//") }
        val shared = written.substringAfter("    fun closeFinished() {\n", "").substringBefore("\n    }\n")
        assertTrue("the shared ending finishes the decoder", "decoder.onClosed()" in shared)
        val src = written.replace("    fun closeFinished() {\n$shared\n    }\n", "").replace("closeFinished()", shared)
        val opener = "synchronized(decoder) {"
        val blocks = generateSequence(src.indexOf(opener)) { at -> src.indexOf(opener, at + 1).takeIf { it >= 0 } }
            .map { start ->
                var depth = 0
                var end = start + opener.length - 1
                while (end < src.length) {
                    if (src[end] == '{') depth++
                    if (src[end] == '}' && --depth == 0) break
                    end++
                }
                src.substring(start, end + 1)
            }
            .filter { it.indexOf(opener, 1) < 0 }
            .toList()
        val finishing = blocks.filter { "decoder.onClosed()" in it || "decoder.accept(" in it }
        assertEquals("the event, the broken and the clean socket close, and the grace", 4, finishing.size)
        for (block in finishing) {
            assertTrue("closes on success under the lock:\n$block", "close()" in block)
            assertTrue("closes on failure under the lock:\n$block", "close(e)" in block)
        }
        for (call in listOf("decoder.onClosed()", "decoder.accept(")) {
            assertEquals(
                "every $call sits in one of those blocks",
                src.split(call).size - 1,
                finishing.sumOf { it.split(call).size - 1 },
            )
        }
    }
}
