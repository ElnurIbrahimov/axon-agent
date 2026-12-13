package me.rerere.ai.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 3.6 - the wire form of a tool call.
 *
 * `inputAsJson()` degrades an unparseable input to `{}` silently. Sending `{}` fabricates a call
 * the model never made - whether the call never ran (the stream was cut, the process died) or ran
 * and answered with an argument error - quietly falsifying the history. The honest form keeps the
 * request valid and says the arguments were incomplete.
 */
class ToolWireArgumentsTest {

    private fun tool(input: String, executed: Boolean = false) = UIMessagePart.Tool(
        toolCallId = "c1",
        toolName = "shell_execute",
        input = input,
        output = if (executed) listOf(UIMessagePart.Text("ok")) else emptyList(),
    )

    @Test
    fun `parseable arguments are normalized as before`() {
        val wire = tool("""{"b":2,"a":1}""").wireArguments()
        val parsed = Json.parseToJsonElement(wire).jsonObject
        assertEquals("1", parsed["a"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `an executed call with odd input is replayed with the marker, not an empty call`() {
        // Its result (an argument error, usually) answers the arguments as they were; `{}` next to
        // it told the model it had made a different call.
        val raw = """{"command":"""
        val parsed = Json.parseToJsonElement(tool(raw, executed = true).wireArguments()).jsonObject
        assertEquals(raw, parsed["__incomplete_streamed_arguments"]?.jsonPrimitive?.contentOrNull)
        assertEquals(parsed, tool(raw, executed = true).wireArgumentsJson())
    }

    @Test
    fun `the marker stays valid JSON for control characters`() {
        val raw = "{\"command\":\"a\tb\r\n\u0001"
        val parsed = Json.parseToJsonElement(tool(raw).wireArguments()).jsonObject
        assertEquals(raw, parsed["__incomplete_streamed_arguments"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `an API's empty error field is not a failure`() {
        // Plenty of APIs answer `"error": null` on success; that result went to Claude as is_error.
        fun result(json: String) = tool("{}", executed = true).copy(output = listOf(UIMessagePart.Text(json)))
        listOf("""{"error":null,"data":1}""", """{"error":false}""", """{"error":""}""", """{"error":"  "}""").forEach { json ->
            assertTrue(json, !result(json).resultIsError)
            assertEquals(json, null, toolOutputErrorMessage(result(json).output))
        }
        assertEquals("tool_failed", toolOutputErrorMessage(result("""{"error":"tool_failed"}""").output))
        assertTrue(result("""{"error":{"code":5}}""").resultIsError)
        assertTrue(result("""{"error":true}""").resultIsError)
    }

    @Test
    fun `only an error envelope counts as a failed result`() {
        assertTrue(tool("{}", executed = true).copy(output = listOf(UIMessagePart.Text("""{"error":"tool_failed"}"""))).resultIsError)
        assertTrue(!tool("{}", executed = true).resultIsError)
        assertTrue("a call that never ran has no result", !tool("{}").resultIsError)
    }

    @Test
    fun `an unexecuted call with cut-off input is not reported as an empty call`() {
        val raw = """{"command":"rm -"""
        val wire = tool(raw).wireArguments()

        val parsed = Json.parseToJsonElement(wire).jsonObject
        assertTrue(
            "must not fabricate an empty arguments object",
            parsed.isNotEmpty(),
        )
        assertTrue("must stay valid JSON", parsed.containsKey("__incomplete_streamed_arguments"))
        assertTrue(
            "the raw text is preserved for inspection",
            parsed["__incomplete_streamed_arguments"]?.jsonPrimitive?.contentOrNull == raw,
        )
    }

    @Test
    fun `the marker survives quotes and newlines in the raw input`() {
        val raw = "{\"command\":\"echo \\\"hi\\\"\nsecond line"
        val parsed = Json.parseToJsonElement(tool(raw).wireArguments()).jsonObject
        assertEquals(
            raw,
            parsed["__incomplete_streamed_arguments"]?.jsonPrimitive?.contentOrNull,
        )
    }

    @Test
    fun `a blank input is still a valid empty call`() {
        assertTrue(Json.parseToJsonElement(tool("").wireArguments()).jsonObject.isEmpty())
    }
}
