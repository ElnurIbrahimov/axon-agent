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
 * `inputAsJson()` degrades an unparseable input to `{}` silently. For an EXECUTED call that is
 * fine (the result already came back). For a call that never executed - the stream was cut, or
 * the process died mid-turn - sending `{}` fabricates a call the model never made and pairs it
 * with an empty `role:"tool"` result, quietly falsifying the history. The honest form keeps the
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
    fun `an executed call with odd input still normalizes to a valid object`() {
        // The side effect already happened; the history only needs a valid shape.
        val wire = tool("""{"command":""", executed = true).wireArguments()
        assertTrue("must stay valid JSON", Json.parseToJsonElement(wire).jsonObject.isEmpty())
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
