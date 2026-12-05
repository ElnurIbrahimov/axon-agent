package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextBudgetPlannerTest {
    @Test
    fun `reported usage is used as baseline for trailing messages`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("prior response")),
                usage = TokenUsage(
                    promptTokens = 5_000,
                    completionTokens = 1_000,
                    totalTokens = 6_000,
                ),
            ),
            UIMessage.user("x".repeat(300)),
        )

        // improve-10 M05 - 300 ASCII chars now estimate 75 (+8 overhead), not 100.
        assertEquals(6_083, ContextBudgetPlanner.estimateInputTokens(messages))
    }

    @Test
    fun `tool output appended after provider usage is included in the next request estimate`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-1",
                        toolName = "read_file",
                        input = "{\"path\":\"notes.txt\"}",
                        output = listOf(UIMessagePart.Text("x".repeat(3_000))),
                    ),
                ),
                usage = TokenUsage(
                    promptTokens = 5_000,
                    completionTokens = 1_000,
                    totalTokens = 6_000,
                ),
            ),
        )

        // M05 - 3_000 chars -> 750 tokens.
        assertEquals(6_750, ContextBudgetPlanner.estimateInputTokens(messages))
    }

    @Test
    fun `context estimate ignores pre compaction provider usage`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("x".repeat(300))),
                usage = TokenUsage(promptTokens = 10_000, completionTokens = 100, totalTokens = 10_100),
            ),
        )

        assertEquals(83, ContextBudgetPlanner.estimateContextTokens(messages))
    }

    @Test
    fun `context estimate conservatively counts CJK tool output`() {
        val messages = listOf(UIMessage.user("文".repeat(300)))

        assertEquals(308, ContextBudgetPlanner.estimateContextTokens(messages))
    }

    @Test
    fun `1,000 Russian characters estimate to about 400 tokens, not 1,000`() {
        // Cyrillic is about 2.5 characters a token, not one; 400 + the 8-token message overhead.
        assertEquals(408, ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user("я".repeat(1_000)))))
        val prose = "Сегодня я проверил почту и ответил на все письма. ".repeat(40).take(1_000)
        val estimate = ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user(prose))) - 8
        assertTrue("estimate was $estimate", estimate in 360..440)
    }

    @Test
    fun `plan triggers at configured percentage`() {
        val below = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = emptyList(),
                usage = TokenUsage(
                    promptTokens = 5_000,
                    completionTokens = 1_000,
                    totalTokens = 6_000,
                ),
            ),
            UIMessage.user("x".repeat(300)),
        )
        val above = below.dropLast(1) + UIMessage.user("x".repeat(1_600))

        assertFalse(ContextBudgetPlanner.plan(below, 8_000, 80).shouldCompact)
        assertTrue(ContextBudgetPlanner.plan(above, 8_000, 80).shouldCompact)
        assertEquals(6_400, ContextBudgetPlanner.plan(above, 8_000, 80).triggerTokens)
        assertEquals(400, ContextBudgetPlanner.plan(above, 8_000, 5).triggerTokens)
    }

    @Test
    fun `plan supports a manual token threshold in thousands`() {
        val messages = listOf(UIMessage.user("x".repeat(48_000)))

        val plan = ContextBudgetPlanner.plan(
            messages = messages,
            contextLength = 128_000,
            thresholdPercent = 80,
            thresholdTokensK = 12,
        )

        assertEquals(12_000, plan.triggerTokens)
        assertTrue(plan.shouldCompact)
    }

    @Test
    fun `plan reserves output and prompt budget before triggering`() {
        val plan = ContextBudgetPlanner.plan(
            messages = listOf(UIMessage.user("x".repeat(28_000))),
            contextLength = 10_000,
            thresholdPercent = 95,
            reservedTokens = 3_000,
        )

        assertEquals(7_000, plan.triggerTokens)
        assertTrue(plan.shouldCompact)
    }

    @Test
    fun `tail selection keeps minimum recent messages`() {
        val messages = List(6) { UIMessage.user("x".repeat(300)) }

        assertEquals(
            2,
            ContextBudgetPlanner.chooseTailStartIndex(
                messages = messages,
                targetTokens = 250,
                minimumRecentMessages = 4,
            ),
        )
    }

    @Test
    fun `a multi-step turn is anchored on its last request, not the summed usage`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("done")),
                usage = TokenUsage(
                    promptTokens = 30_000,
                    completionTokens = 300,
                    totalTokens = 30_300,
                    lastRequestPromptTokens = 12_000,
                ),
            ),
        )

        assertEquals(12_300, ContextBudgetPlanner.estimateInputTokens(messages))
    }

    /**
     * Two provider reports around [grown]: the first request carried 9_000 tokens of system
     * prompt and tool schemas, the second the same plus the reply and the new user message.
     */
    private fun twoReports(char: String, secondUsage: TokenUsage): Pair<List<UIMessage>, Long> {
        val firstReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("ok")),
            usage = TokenUsage(promptTokens = 9_000, completionTokens = 10, totalTokens = 9_010),
        )
        val newUser = UIMessage.user(char.repeat(3_000))
        val messages = listOf(
            UIMessage.user("hello"),
            firstReply,
            newUser,
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok")), usage = secondUsage),
        )
        val growth = ContextBudgetPlanner.estimateMessageTokens(firstReply) + ContextBudgetPlanner.estimateMessageTokens(newUser)
        return messages to growth
    }

    @Test
    fun `calibration uses the last request's prompt of a multi-step turn`() {
        val key = "multi-step-model"
        // Ten summed requests would read as a huge growth; the last request grew by 500.
        val (input, growth) = twoReports(
            "x",
            TokenUsage(promptTokens = 60_000, completionTokens = 10, totalTokens = 60_010, lastRequestPromptTokens = 9_500),
        )
        ContextBudgetPlanner.estimateInputTokens(input, key)

        val expected = (83.0 * (500.0 / growth)).toInt()
        assertEquals(expected, ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user("x".repeat(300))), key))
    }

    // ---- improve-10 M05 - per-model calibration ----

    @Test
    fun `local estimates calibrate against provider-reported usage per model`() {
        val key = "test-model-m05"
        // The prompt grew by 500 tokens while the local estimate of what was added is ~760:
        // factor ~0.66. The 9_000 tokens of system prompt and tools are in both reports and
        // used to be read as message text, pinning the factor at its upper clamp.
        val (calibrationInput, growth) = twoReports(
            "x",
            TokenUsage(promptTokens = 9_500, completionTokens = 10, totalTokens = 9_510),
        )
        ContextBudgetPlanner.estimateInputTokens(calibrationInput, key)
        val expected = (83.0 * (500.0 / growth)).toInt()
        assertEquals(expected, ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user("x".repeat(300))), key))
        // A different key is untouched.
        assertEquals(83, ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user("x".repeat(300))), "other-model-m05"))
        // Without a key the raw heuristic applies.
        assertEquals(83, ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user("x".repeat(300)))))
    }

    @Test
    fun `the calibration clamps and converges without oscillating`() {
        val key = "clamped-model-m05"
        // Observe an absurdly low ratio repeatedly: the stored factor lands at the clamp.
        repeat(5) {
            ContextBudgetPlanner.estimateInputTokens(
                twoReports("y", TokenUsage(promptTokens = 9_100, completionTokens = 0, totalTokens = 9_100)).first,
                key,
            )
        }
        // 83 * 0.6 (the lower clamp) = 49.8 -> 49.
        assertEquals(49, ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user("y".repeat(300))), key))
    }

    private fun stepTool(id: String) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "read_file",
        input = "{\"path\":\"$id.txt\"}",
        output = listOf(UIMessagePart.Text("x".repeat(8_000))),
    )

    /**
     * A reply of two steps: a read_file call with its result, then the answer. The tests set its
     * [lastRequestPromptTokens] to the first report plus the exact local estimate of what was
     * added in between, so a correct calibration reads a factor of 1.0.
     */
    private fun twoStepReply(lastRequestPromptTokens: Int) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(stepTool("step1"), UIMessagePart.Text("now the summary")),
        usage = TokenUsage(
            promptTokens = 9_000 + lastRequestPromptTokens,
            completionTokens = 40,
            totalTokens = 9_040 + lastRequestPromptTokens,
            lastRequestPromptTokens = lastRequestPromptTokens,
        ),
    )

    private fun stepTokens(): Long = ContextBudgetPlanner.estimateMessageTokens(
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(stepTool("step1"))),
    ) - 8

    @Test
    fun `a two-step reply's later estimate stays within 10 percent`() {
        val key = "two-step-model"
        val firstReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("ok")),
            usage = TokenUsage(promptTokens = 9_000, completionTokens = 10, totalTokens = 9_010),
        )
        val newUser = UIMessage.user("x".repeat(3_000))
        // The last request carried the reply's own first step (call + 8,000-char result) too.
        val added = ContextBudgetPlanner.estimateMessageTokens(firstReply) +
            ContextBudgetPlanner.estimateMessageTokens(newUser) + stepTokens()
        val messages = listOf(UIMessage.user("hello"), firstReply, newUser, twoStepReply(9_000 + added.toInt()))
        ContextBudgetPlanner.estimateInputTokens(messages, key)

        val later = ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user("x".repeat(300))), key)
        assertTrue("estimate was $later, the heuristic says 83", later in 75..91)
    }

    @Test
    fun `two multi-step replies in a row calibrate to the same factor`() {
        val key = "two-multi-step-model"
        // The first reply's own first step was already in its report, so only its last step and
        // what followed it are new in the second.
        val firstReply = twoStepReply(9_000)
        val newUser = UIMessage.user("x".repeat(3_000))
        val added = ContextBudgetPlanner.estimateMessageTokens(firstReply) - stepTokens() +
            ContextBudgetPlanner.estimateMessageTokens(newUser) + stepTokens()
        val messages = listOf(UIMessage.user("hello"), firstReply, newUser, twoStepReply(9_000 + added.toInt()))
        ContextBudgetPlanner.estimateInputTokens(messages, key)

        val later = ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user("x".repeat(300))), key)
        assertTrue("estimate was $later, the heuristic says 83", later in 75..91)
    }

    @Test
    fun `only the last step's tool results count as new after the reported usage`() {
        // One reply holds every step; its usage is the latest request's, which already carried
        // step 1's output. Counting all outputs again made compaction fire far too early.
        val big = "x".repeat(40_000)
        fun tool(id: String) = UIMessagePart.Tool(
            toolCallId = id, toolName = "read_file", input = "{}", output = listOf(UIMessagePart.Text(big)),
        )
        val reply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(tool("step1"), UIMessagePart.Text("now the second file"), tool("step2")),
        )

        val counted = ContextBudgetPlanner.estimatePostUsageToolOutputTokens(reply)
        val oneOutput = ContextBudgetPlanner.estimatePostUsageToolOutputTokens(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool("only"))),
        )

        assertEquals(oneOutput, counted)
    }
}
