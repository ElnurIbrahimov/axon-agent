package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DeepSeek sometimes leaks its own tool-call markup ("DSML") into `content` instead of
 * `tool_calls`: the user saw `<｜DSML｜ calls>…` as the reply and the tool never ran. The decoder
 * now holds the markup back, turns a finished block into real tool calls and never shows it.
 */
class DsmlToolCallsTest {

    private val v41Block = "<｜DSML｜ calls>\n" +
        "<｜DSML｜ invoke name=\"use_skill\">\n" +
        "<｜DSML｜ parameter name=\"name\" string=\"true\">agent-core</｜DSML｜ parameter>\n" +
        "</｜DSML｜ invoke>\n" +
        "</｜DSML｜ calls>"

    private fun deltaEvent(field: String, text: String) =
        SseEvent(data = """{"id":"c1","model":"deepseek-v4-flash","choices":[{"delta":{"$field":${JsonPrimitive(text)}}}]}""")

    private val stopEvent = SseEvent(data = """{"id":"c1","choices":[{"delta":{},"finish_reason":"stop"}]}""")
    private val doneEvent = SseEvent(data = "[DONE]")

    /** Every chunk one decoder produces for [contentPieces] followed by a normal stop. */
    private fun decode(contentPieces: List<String>, field: String = "content"): List<StreamChunk> {
        val decoder = ChatCompletionsStreamDecoder()
        return contentPieces.flatMap { decoder.accept(deltaEvent(field, it)).chunks } +
            decoder.accept(stopEvent).chunks +
            decoder.accept(doneEvent).chunks
    }

    private fun List<StreamChunk>.visibleText() =
        filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }

    private fun List<StreamChunk>.reply(): UIMessage {
        val handler = StreamChunkHandler(Model(modelId = "deepseek-v4-flash"))
        var messages = listOf(UIMessage.user("remember this"))
        forEach { messages = handler.handle(messages, it) }
        return messages.last()
    }

    private fun args(input: String) = Json.parseToJsonElement(input).jsonObject

    @Test
    fun `the leaked block becomes a real call at every split offset`() {
        val before = "Saving that now.\n\n"
        val after = "\nDone."
        val content = before + v41Block + after
        for (cut in 0..content.length) {
            val chunks = decode(listOf(content.substring(0, cut), content.substring(cut)))
            assertEquals("cut=$cut", before + after, chunks.visibleText())
            val reply = chunks.reply()
            val tool = reply.parts.filterIsInstance<UIMessagePart.Tool>().single()
            assertEquals("cut=$cut", "use_skill", tool.toolName)
            assertEquals("cut=$cut", args("""{"name":"agent-core"}"""), args(tool.input))
            assertTrue("cut=$cut", isDsmlCallId(tool.toolCallId))
            assertEquals("cut=$cut", "tool_calls", chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
        }
    }

    @Test
    fun `a block streamed one character at a time shows nothing and runs once`() {
        val chunks = decode(v41Block.map { it.toString() })
        assertEquals("", chunks.visibleText())
        val tool = chunks.reply().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("use_skill", tool.toolName)
        assertEquals(args("""{"name":"agent-core"}"""), args(tool.input))
    }

    @Test
    fun `three-way splits never show a bar or the token`() {
        val content = "Hi " + v41Block + " bye"
        for (a in 0..content.length step 3) {
            for (b in a..content.length step 5) {
                val chunks = decode(listOf(content.substring(0, a), content.substring(a, b), content.substring(b)))
                val text = chunks.visibleText()
                assertEquals("a=$a b=$b", "Hi  bye", text)
                assertFalse(text.contains("DSML"))
                assertEquals(1, chunks.filterIsInstance<StreamChunk.ToolCallStart>().size)
            }
        }
    }

    @Test
    fun `several invokes become several calls with distinct ids`() {
        val block = "<｜DSML｜ calls>\n" +
            "<｜DSML｜ invoke name=\"memory_save\">\n" +
            "<｜DSML｜ parameter name=\"fact\" string=\"true\">İlqar lives in Baku</｜DSML｜ parameter>\n" +
            "</｜DSML｜ invoke>\n" +
            "<｜DSML｜ invoke name=\"memory_save\">\n" +
            "<｜DSML｜ parameter name=\"fact\" string=\"true\">Şəbnəm works at Azercell</｜DSML｜ parameter>\n" +
            "</｜DSML｜ invoke>\n" +
            "<｜DSML｜ invoke name=\"search::lookup\">\n" +
            "</｜DSML｜ invoke>\n" +
            "</｜DSML｜ calls>"
        val tools = decode(listOf(block)).reply().parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(listOf("memory_save", "memory_save", "search::lookup"), tools.map { it.toolName })
        assertEquals(3, tools.map { it.toolCallId }.distinct().size)
        assertEquals(args("""{"fact":"İlqar lives in Baku"}"""), args(tools[0].input))
        assertEquals(args("""{"fact":"Şəbnəm works at Azercell"}"""), args(tools[1].input))
        assertEquals(args("{}"), args(tools[2].input))
    }

    @Test
    fun `string true is verbatim and string false is JSON`() {
        val call = parseDsmlInvokes(
            "<｜DSML｜ invoke name=\"t\">\n" +
                "<｜DSML｜ parameter name=\"id\" string=\"true\">42</｜DSML｜ parameter>\n" +
                "<｜DSML｜ parameter name=\"count\" string=\"false\">5</｜DSML｜ parameter>\n" +
                "<｜DSML｜ parameter name=\"flag\" string=\"false\">true</｜DSML｜ parameter>\n" +
                "<｜DSML｜ parameter name=\"list\" string=\"false\">[1, \"a\", {\"k\": null}]</｜DSML｜ parameter>\n" +
                "<｜DSML｜ parameter name=\"loose\" string=\"false\">not json</｜DSML｜ parameter>\n" +
                "<｜DSML｜ parameter name=\"text\" string=\"true\"> a \"quoted\"\nline </｜DSML｜ parameter>\n" +
                "</｜DSML｜ invoke>",
        ).single()
        assertEquals("t", call.name)
        assertEquals(
            args("""{"id":"42","count":5,"flag":true,"list":[1,"a",{"k":null}],"loose":"not json","text":" a \"quoted\"\nline "}"""),
            args(call.argumentsJson),
        )
    }

    @Test
    fun `the V4 and leaked ASCII-bar spellings are recognised too`() {
        val v4 = "<｜DSML｜tool_calls>\n<｜DSML｜invoke name=\"a\">\n" +
            "<｜DSML｜parameter name=\"x\" string=\"false\">1</｜DSML｜parameter>\n" +
            "</｜DSML｜invoke>\n</｜DSML｜tool_calls>"
        val ascii = "<||DSML||tool_calls><||DSML||invoke name=\"b\">" +
            "<||DSML||parameter name=\"y\" string=\"true\">z</||DSML||parameter>" +
            "</||DSML||invoke></||DSML||tool_calls>"
        val chunks = decode(listOf("one ", v4, " two ", ascii, " three"))
        assertEquals("one  two  three", chunks.visibleText())
        val tools = chunks.reply().parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(listOf("a", "b"), tools.map { it.toolName })
        assertEquals(args("""{"x":1}"""), args(tools[0].input))
        assertEquals(args("""{"y":"z"}"""), args(tools[1].input))
    }

    @Test
    fun `a malformed block is dropped without a call and the text around it survives`() {
        val chunks = decode(listOf("before ", "<｜DSML｜ calls>\ngarbage <b>not an invoke</b>\n</｜DSML｜ calls>", " after"))
        assertEquals("before  after", chunks.visibleText())
        assertTrue(chunks.filterIsInstance<StreamChunk.ToolCallStart>().isEmpty())
        assertEquals("stop", chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
    }

    @Test
    fun `a block still open when the stream ends is never shown`() {
        val chunks = decode(listOf("kept ", "<｜DSML｜ calls>\n<｜DSML｜ invoke name=\"use_skill\">\n<｜DSML｜ parameter name=\"na"))
        assertEquals("kept ", chunks.visibleText())
        assertTrue(chunks.filterIsInstance<StreamChunk.ToolCallStart>().isEmpty())
    }

    @Test
    fun `an unclosed wrapper still runs the invokes that did finish`() {
        val chunks = decode(listOf("<｜DSML｜ calls>\n<｜DSML｜ invoke name=\"a\">\n</｜DSML｜ invoke>\n"))
        assertEquals("", chunks.visibleText())
        assertEquals(listOf("a"), chunks.reply().parts.filterIsInstance<UIMessagePart.Tool>().map { it.toolName })
    }

    @Test
    fun `plain text that mentions DSML is untouched at every split offset`() {
        val content = "DSML is DeepSeek's markup. A <b>tag</b>, x < | y, a <|im_start|> token, " +
            "||DSML|| with no bracket and 3 < 4."
        for (cut in 0..content.length) {
            val chunks = decode(listOf(content.substring(0, cut), content.substring(cut)))
            assertEquals("cut=$cut", content, chunks.visibleText())
            assertTrue(chunks.filterIsInstance<StreamChunk.ToolCallStart>().isEmpty())
        }
    }

    @Test
    fun `a possible tag start left at the end of the stream is released as text`() {
        assertEquals("3 <", decode(listOf("3 <")).visibleText())
        assertEquals("a <｜DS", decode(listOf("a <", "｜DS")).visibleText())
    }

    @Test
    fun `a stray closing tag is dropped`() {
        assertEquals("a  b", decode(listOf("a </｜DSML｜ calls> b")).visibleText())
    }

    @Test
    fun `markup in the reasoning is hidden and runs when the reply has no answer`() {
        val decoder = ChatCompletionsStreamDecoder()
        val chunks = decoder.accept(deltaEvent("reasoning_content", "Let me load it.\n\n$v41Block")).chunks +
            decoder.accept(stopEvent).chunks + decoder.accept(doneEvent).chunks
        val reasoning = chunks.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text }
        assertEquals("Let me load it.\n\n", reasoning)
        val tool = chunks.reply().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("use_skill", tool.toolName)
        assertEquals("tool_calls", chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
    }

    @Test
    fun `markup in the reasoning does not run when the reply answered in text`() {
        val decoder = ChatCompletionsStreamDecoder()
        val chunks = decoder.accept(deltaEvent("reasoning_content", "Maybe $v41Block no.")).chunks +
            decoder.accept(deltaEvent("content", "Here is the answer.")).chunks +
            decoder.accept(stopEvent).chunks + decoder.accept(doneEvent).chunks
        assertEquals("Maybe  no.", chunks.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text })
        assertEquals("Here is the answer.", chunks.visibleText())
        assertTrue(chunks.filterIsInstance<StreamChunk.ToolCallStart>().isEmpty())
        assertEquals("stop", chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
    }

    @Test
    fun `the non-streaming reply is cleaned the same way`() {
        val recovered = recoverDsmlToolCalls(
            content = "Saving.\n\n$v41Block",
            reasoning = "think",
            hasNativeToolCalls = false,
        )
        assertEquals("Saving.\n\n", recovered.content)
        assertEquals("think", recovered.reasoning)
        assertEquals("use_skill", recovered.calls.single().name)

        val untouched = recoverDsmlToolCalls(content = "no markup", reasoning = null, hasNativeToolCalls = true)
        assertEquals("no markup", untouched.content)
        assertNull(untouched.reasoning)
        assertTrue(untouched.calls.isEmpty())
    }

    @Test
    fun `a recovered call turns a stop finish into tool_calls`() {
        val withCall = UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = dsmlCallId("abcd1234", 0), toolName = "t", input = "{}")),
        )
        val nativeCall = UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "call_x", toolName = "t", input = "{}")),
        )
        assertEquals("tool_calls", dsmlAwareFinishReason("stop", withCall))
        assertEquals("length", dsmlAwareFinishReason("length", withCall))
        assertEquals("stop", dsmlAwareFinishReason("stop", nativeCall))
        assertFalse(dsmlCallId("abcd1234", 0).contains(':'))
    }

    @Test
    fun `an old saved reply shows without its markup, and plain mentions stay`() {
        val shown = stripDsmlMarkup("Let me check.\n" + v41Block + "\nDone.")
        assertFalse(shown, shown.contains("DSML"))
        assertTrue(shown, shown.contains("Let me check.") && shown.contains("Done."))
        assertEquals("DSML is DeepSeek's tool markup.", stripDsmlMarkup("DSML is DeepSeek's tool markup."))
    }
}
