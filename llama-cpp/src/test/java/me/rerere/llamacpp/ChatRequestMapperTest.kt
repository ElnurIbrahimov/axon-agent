package me.rerere.llamacpp

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRequestMapperTest {

    @Test
    fun `a user message becomes an openai shaped message`() {
        val json = JSONObject(
            ChatRequestMapper.toRequestJson(listOf(UIMessage.user("hello")), emptyList())
        )
        val messages = json.getJSONArray("messages")
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("hello", messages.getJSONObject(0).getString("content"))
    }

    @Test
    fun `no tools means no tools key rather than an empty array`() {
        // An empty tools array makes some templates emit a tool preamble for nothing.
        val json = JSONObject(
            ChatRequestMapper.toRequestJson(listOf(UIMessage.user("hi")), emptyList())
        )
        assertTrue("tools must be absent when none are declared", !json.has("tools"))
    }

    @Test
    fun `temperature and top_p are sent when the assistant sets them`() {
        val json = JSONObject(
            ChatRequestMapper.toRequestJson(
                messages = listOf(UIMessage.user("hi Sam")),
                tools = emptyList(),
                temperature = 0.3f,
                topP = 0.6f,
            )
        )
        assertEquals(0.3, json.getDouble("temperature"), 1e-6)
        assertEquals(0.6, json.getDouble("top_p"), 1e-6)
    }

    @Test
    fun `a temperature of zero is sent, not mistaken for unset`() {
        // Zero is the greedy setting that makes replies repeatable, so it must reach the sampler.
        val json = JSONObject(
            ChatRequestMapper.toRequestJson(listOf(UIMessage.user("hi")), emptyList(), temperature = 0f)
        )
        assertEquals(0.0, json.getDouble("temperature"), 0.0)
        assertFalse("an unset top_p must stay absent", json.has("top_p"))
    }

    @Test
    fun `unset sampling settings leave their keys out so llama_cpp keeps its defaults`() {
        val json = JSONObject(
            ChatRequestMapper.toRequestJson(listOf(UIMessage.user("hi Dana")), emptyList())
        )
        assertFalse("temperature must be absent when unset", json.has("temperature"))
        assertFalse("top_p must be absent when unset", json.has("top_p"))
    }

    @Test
    fun `top_k and the repeat penalty are sent when given, a top_k of zero included`() {
        // Zero is how a model card turns top-k off, so it must reach the sampler.
        val json = JSONObject(
            ChatRequestMapper.toRequestJson(
                messages = listOf(UIMessage.user("hi Aiko")),
                tools = emptyList(),
                topK = 0,
                repeatPenalty = 1.1f,
            )
        )
        assertEquals(0, json.getInt("top_k"))
        assertEquals(1.1, json.getDouble("repeat_penalty"), 1e-6)
        assertFalse(
            "absent unless given",
            JSONObject(ChatRequestMapper.toRequestJson(listOf(UIMessage.user("hi")), emptyList())).let { it.has("top_k") || it.has("repeat_penalty") },
        )
    }

    @Test
    fun `a repeat penalty llama_cpp would refuse is left out`() {
        listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY).forEach { penalty ->
            val json = JSONObject(
                ChatRequestMapper.toRequestJson(listOf(UIMessage.user("hi Omar")), emptyList(), repeatPenalty = penalty)
            )
            assertFalse("$penalty", json.has("repeat_penalty"))
        }
    }

    @Test
    fun `non-finite sampling settings are left out instead of breaking the request`() {
        val json = JSONObject(
            ChatRequestMapper.toRequestJson(
                messages = listOf(UIMessage.user("hi Leonie")),
                tools = emptyList(),
                temperature = Float.NaN,
                topP = Float.POSITIVE_INFINITY,
            )
        )
        assertFalse("a NaN temperature must be absent", json.has("temperature"))
        assertFalse("an infinite top_p must be absent", json.has("top_p"))
        assertEquals("hi Leonie", json.getJSONArray("messages").getJSONObject(0).getString("content"))
    }

    private fun requestAt(level: ReasoningLevel?) = JSONObject(
        ChatRequestMapper.toRequestJson(listOf(UIMessage.user("hi Noor")), emptyList(), reasoningLevel = level)
    )

    @Test
    fun `off and auto say no thinking out loud and send no effort or budget`() {
        // The template's own default is to think, so leaving the key out would make every
        // thinking model think; AUTO means no thinking on a local model.
        for (level in listOf(ReasoningLevel.OFF, ReasoningLevel.AUTO)) {
            val json = requestAt(level)
            assertTrue("$level must send enable_thinking", json.has("enable_thinking"))
            assertFalse("$level must not think", json.getBoolean("enable_thinking"))
            assertFalse("$level sends no reasoning_effort", json.has("chat_template_kwargs"))
            assertFalse("$level sends no budget", json.has("reasoning_budget_tokens"))
        }
    }

    @Test
    fun `each thinking level sends its effort and caps the thinking at its budget`() {
        val effort = mapOf(
            ReasoningLevel.LOW to "low",
            ReasoningLevel.MEDIUM to "low",
            ReasoningLevel.HIGH to "high",
            ReasoningLevel.XHIGH to "high",
            ReasoningLevel.MAX to "high",
        )
        assertEquals(
            "every level is either a thinking one here or OFF/AUTO",
            ReasoningLevel.entries.toSet(),
            effort.keys + ReasoningLevel.OFF + ReasoningLevel.AUTO,
        )
        for ((level, expected) in effort) {
            val json = requestAt(level)
            assertTrue("$level must think", json.getBoolean("enable_thinking"))
            assertEquals("$level effort", expected, json.getJSONObject("chat_template_kwargs").getString("reasoning_effort"))
            assertEquals("$level budget", level.budgetTokens, json.getInt("reasoning_budget_tokens"))
            assertTrue("$level budget is a real cap", json.getInt("reasoning_budget_tokens") > 0)
        }
    }

    @Test
    fun `the thinking budget always leaves room for the answer`() {
        // The default 2048-token reply: thinking gets at most 1536, whatever the level asks for.
        // A HIGH budget (8000) used to outrun the reply, which ended mid-thought with no answer.
        assertEquals(1_000, ChatRequestMapper.thinkingBudget(ReasoningLevel.LOW, 2_048))
        assertEquals(1_536, ChatRequestMapper.thinkingBudget(ReasoningLevel.MEDIUM, 2_048))
        assertEquals(1_536, ChatRequestMapper.thinkingBudget(ReasoningLevel.HIGH, 2_048))
        // A small reply keeps half for the answer; a large one lets the level's budget through.
        assertEquals(256, ChatRequestMapper.thinkingBudget(ReasoningLevel.HIGH, 512))
        assertEquals(8_000, ChatRequestMapper.thinkingBudget(ReasoningLevel.HIGH, 16_384))

        val json = org.json.JSONObject(
            ChatRequestMapper.toRequestJson(emptyList(), emptyList(), reasoningLevel = ReasoningLevel.HIGH, replyTokens = 2_048),
        )
        assertEquals(1_536, json.getInt("reasoning_budget_tokens"))
    }

    @Test
    fun `no reasoning level sends no thinking settings at all`() {
        // What a model whose template cannot think gets.
        val json = requestAt(null)
        assertFalse(json.has("enable_thinking"))
        assertFalse(json.has("chat_template_kwargs"))
        assertFalse(json.has("reasoning_budget_tokens"))
    }

    @Test
    fun `tool declaration byte counts match the emitted json`() {
        // The planner budgets on these counts, so they must describe what is really sent.
        val tools = TestTools.two()
        val declarations = ChatRequestMapper.toolDeclarations(tools)
        val emitted = JSONObject(ChatRequestMapper.toRequestJson(listOf(UIMessage.user("x")), tools))
            .getJSONArray("tools")

        assertEquals(tools.size, declarations.size)
        repeat(emitted.length()) { i ->
            val actualBytes = emitted.getJSONObject(i).toString().toByteArray().size
            val claimed = declarations[i].jsonBytes
            // Both call sites run the same private toolsArray() builder over the same
            // tools list, so the true difference is always exactly 0, not merely close.
            // Exact equality catches a future regression that slack would hide, e.g. one
            // call site accidentally routed through a different JSON config.
            assertEquals(
                "declared $claimed bytes but emitted $actualBytes for ${declarations[i].name}",
                claimed,
                actualBytes,
            )
        }
    }

    @Test
    fun `text, an executed tool call, and more text become three ordered messages`() {
        // The tool result must sit between the two assistant turns, not after both, and
        // the two texts must not be glued together into a single assistant message.
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Let me check."),
                UIMessagePart.Tool(
                    toolCallId = "1",
                    toolName = "get_weather",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("sunny")),
                ),
                UIMessagePart.Text("It's sunny."),
            ),
        )

        val messages = JSONObject(
            ChatRequestMapper.toRequestJson(listOf(message), emptyList())
        ).getJSONArray("messages")

        assertEquals(3, messages.length())

        val firstTurn = messages.getJSONObject(0)
        assertEquals("assistant", firstTurn.getString("role"))
        assertEquals("Let me check.", firstTurn.getString("content"))
        val calls = firstTurn.getJSONArray("tool_calls")
        assertEquals(1, calls.length())
        assertEquals("1", calls.getJSONObject(0).getString("id"))
        assertEquals("function", calls.getJSONObject(0).getString("type"))
        val function = calls.getJSONObject(0).getJSONObject("function")
        assertEquals("get_weather", function.getString("name"))
        assertEquals("{}", function.getString("arguments"))

        val toolResult = messages.getJSONObject(1)
        assertEquals("tool", toolResult.getString("role"))
        assertEquals("get_weather", toolResult.getString("name"))
        assertEquals("1", toolResult.getString("tool_call_id"))
        assertEquals("sunny", toolResult.getString("content"))

        val secondTurn = messages.getJSONObject(2)
        assertEquals("assistant", secondTurn.getString("role"))
        assertEquals("It's sunny.", secondTurn.getString("content"))
        assertFalse("second turn called nothing", secondTurn.has("tool_calls"))
    }

    @Test
    fun `an unexecuted tool call is never sent as a tool_calls entry`() {
        // Pending (not-yet-approved) tool calls have no output yet. Sending one in
        // tool_calls with no matching tool message would leave an orphaned
        // tool_call_id, which a strict template rejects the whole conversation for.
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "1",
                    toolName = "get_weather",
                    input = "{}",
                    output = emptyList(),
                ),
            ),
        )

        val json = ChatRequestMapper.toRequestJson(listOf(message), emptyList())
        assertFalse("pending tool call must not appear in the wire format", json.contains("tool_calls"))
        assertFalse("pending tool call must not appear as a tool result", json.contains("\"role\":\"tool\""))
    }

    private fun rendered(messages: List<UIMessage>) =
        JSONObject(ChatRequestMapper.toRequestJson(messages, emptyList())).getJSONArray("messages").let { array ->
            (0 until array.length()).map { array.getJSONObject(it).getString("role") to array.getJSONObject(it).getString("content") }
        }

    private fun systemWith(vararg parts: UIMessagePart.Text) = UIMessage(role = MessageRole.SYSTEM, parts = parts.toList())

    private val block = ChatRequestMapper.leadsFirstUserMessage("\n\n<context>\nToday is Monday.\n</context>")

    @Test
    fun `a chat's block leads the first user message, before the context that message carries`() {
        val first = UIMessage.user("Plan the trip.").copy(
            parts = listOf(UIMessagePart.Text("<context>\nRecalled: maps\n</context>\n\n"), UIMessagePart.Text("Plan the trip.")),
        )
        val messages = listOf(systemWith(UIMessagePart.Text("Be kind."), block), first, UIMessage.assistant("Day one..."), UIMessage.user("And?"))

        assertEquals(
            listOf(
                "system" to "Be kind.",
                "user" to "<context>\nToday is Monday.\n</context>\n\n<context>\nRecalled: maps\n</context>\n\nPlan the trip.",
                "assistant" to "Day one...",
                "user" to "And?",
            ),
            rendered(messages),
        )
        // The history trimmed of its first turn: the first user message kept gets it.
        assertEquals(
            listOf("system" to "Be kind.", "user" to "<context>\nToday is Monday.\n</context>\n\nAnd?"),
            rendered(listOf(messages[0], messages[3])),
        )
    }

    @Test
    fun `a system message holding only the block keeps it, and so does a request with no user message`() {
        // Sent without a system message, a template may write a persona of its own (Nanbeige's does):
        // the request stays as it was before the block could move.
        val alone = ChatRequestMapper.leadsFirstUserMessage("<context>\nToday is Monday.\n</context>")
        assertEquals(
            listOf("system" to "<context>\nToday is Monday.\n</context>", "user" to "Hi."),
            rendered(listOf(systemWith(alone), UIMessage.user("Hi."))),
        )
        assertEquals(
            "blank text of its own is nothing",
            listOf("system" to " <context>\nToday is Monday.\n</context>", "user" to "Hi."),
            rendered(listOf(systemWith(UIMessagePart.Text(" "), alone), UIMessage.user("Hi."))),
        )
        assertEquals(
            listOf("system" to "Be kind.\n\n<context>\nToday is Monday.\n</context>"),
            rendered(listOf(systemWith(UIMessagePart.Text("Be kind."), block))),
        )
        // Unmarked, it is system text as before.
        assertEquals(
            listOf("system" to "Be kind.\n\n<context>\nToday is Monday.\n</context>", "user" to "Hi."),
            rendered(listOf(systemWith(UIMessagePart.Text("Be kind."), UIMessagePart.Text(block.text)), UIMessage.user("Hi."))),
        )
    }

    @Test
    fun `only a request that asks has its shared start found`() {
        val chat = JSONObject(ChatRequestMapper.toRequestJson(listOf(UIMessage.user("Hi.")), emptyList(), sharedStart = true))
        val helper = JSONObject(ChatRequestMapper.toRequestJson(listOf(UIMessage.user("Hi.")), emptyList()))
        assertTrue(chat.getBoolean("shared_start"))
        assertFalse(helper.has("shared_start"))
    }
}
