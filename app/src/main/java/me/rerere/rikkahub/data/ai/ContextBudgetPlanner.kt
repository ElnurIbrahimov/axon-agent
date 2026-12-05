package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

data class ContextBudgetPlan(
    val estimatedInputTokens: Int,
    val triggerTokens: Int,
    val shouldCompact: Boolean,
)

/**
 * Conservative provider-independent context estimator.
 *
 * The most recent real usage is preferred because it includes provider-specific system and
 * tool-schema overhead. Messages added after that response are estimated locally. Providers
 * that do not report usage fall back to estimating the complete message list.
 */
object ContextBudgetPlanner {
    // Was 3 (a ~33% overcount that triggered compaction early and burned
    // an extra map-reduce pass). 4 matches the provider rule-of-thumb for prose; the
    // usage-anchored path below is ground truth wherever a provider reports usage, and the
    // per-model calibration factor corrects the remainder.
    private const val CHARS_PER_TOKEN = 4
    private const val MESSAGE_OVERHEAD_TOKENS = 8
    private const val MEDIA_PART_TOKENS = 1_024

    /**
     * Per-model calibration of the local character heuristic against the
     * provider's own usage reports: observed = reportedPromptTokens / local estimate of the
     * same input, EMA'd and clamped. In-process only (resets on restart - the anchored
     * usage path needs no calibration at all; this only sharpens the local remainder).
     */
    private val calibrationFactors = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private const val CALIBRATION_MIN = 0.6
    /** Smaller growth between two reports is mostly noise (the per-turn context block varies). */
    private const val MIN_CALIBRATION_GROWTH_TOKENS = 200L

    private fun hasReportedUsage(message: UIMessage): Boolean {
        val usage = message.usage
        return usage != null && (usage.totalTokens > 0 || usage.promptTokens + usage.completionTokens > 0)
    }
    private const val CALIBRATION_MAX = 1.6

    private fun factorFor(modelKey: String?): Double =
        modelKey?.let { calibrationFactors[it] }?.coerceIn(CALIBRATION_MIN, CALIBRATION_MAX) ?: 1.0

    private fun calibrate(modelKey: String?, observed: Double) {
        if (modelKey == null || observed <= 0.0 || !observed.isFinite()) return
        val bounded = observed.coerceIn(0.4, 2.5)
        calibrationFactors.merge(modelKey, bounded) { old, new -> old * 0.7 + new * 0.3 }
    }

    fun plan(
        messages: List<UIMessage>,
        contextLength: Int,
        thresholdPercent: Int,
        thresholdTokensK: Int? = null,
        reservedTokens: Int = 0,
        modelKey: String? = null,
    ): ContextBudgetPlan {
        require(contextLength > 0) { "contextLength must be positive" }
        val normalizedThreshold = thresholdPercent.coerceIn(5, 95)
        val safeInputBudget = (contextLength.toLong() - reservedTokens.coerceAtLeast(0).toLong())
            .coerceAtLeast(1L)
        val configuredTriggerTokens = thresholdTokensK?.let { tokensK ->
            (tokensK.toLong().coerceAtLeast(1L) * 1_000L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        } ?: (contextLength.toLong() * normalizedThreshold / 100L)
            .coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val triggerTokens = minOf(configuredTriggerTokens.toLong(), safeInputBudget)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val estimatedInputTokens = estimateInputTokens(messages, modelKey)
        return ContextBudgetPlan(
            estimatedInputTokens = estimatedInputTokens,
            triggerTokens = triggerTokens,
            shouldCompact = estimatedInputTokens >= triggerTokens,
        )
    }

    fun estimateInputTokens(messages: List<UIMessage>, modelKey: String? = null): Int {
        val usageIndex = messages.indexOfLast { message ->
            val usage = message.usage
            usage != null && (usage.totalTokens > 0 || usage.promptTokens + usage.completionTokens > 0)
        }
        val factor = factorFor(modelKey)
        val estimate = if (usageIndex >= 0) {
            val usage = messages[usageIndex].usage!!
            // A multi-step turn's usage sums every request it made. The context is the last
            // request's prompt plus what came back (the summed completions over-count a little,
            // which errs toward compacting early), not that sum.
            val promptTokens = usage.lastRequestPromptTokens.takeIf { it > 0 } ?: usage.promptTokens
            val reportedTotal = if (usage.lastRequestPromptTokens > 0) {
                usage.lastRequestPromptTokens + usage.completionTokens
            } else {
                usage.totalTokens.takeIf { it > 0 } ?: (usage.promptTokens + usage.completionTokens)
            }
            // Calibrate the local heuristic against how much the prompt GREW between this report
            // and the previous one: the system prompt and tool schemas sit in both and cancel.
            // Dividing the whole prompt by the messages alone counted them as message text, so
            // the factor sat at its upper clamp and compaction ran early. Each report is its
            // reply's last request, which already held that reply's earlier steps: the newer
            // reply's count as growth, the older reply's were in both reports.
            val previousIndex = (usageIndex - 1 downTo 0).firstOrNull { hasReportedUsage(messages[it]) }
            if (promptTokens > 0 && previousIndex != null) {
                val previous = messages[previousIndex].usage!!
                val previousPrompt = previous.lastRequestPromptTokens.takeIf { it > 0 } ?: previous.promptTokens
                val grown = promptTokens - previousPrompt
                val estimatedGrowth = messages.subList(previousIndex, usageIndex).sumOf(::estimateMessageTokens) -
                    earlierStepTokens(messages[previousIndex]) + earlierStepTokens(messages[usageIndex])
                if (previousPrompt > 0 && grown > 0 && estimatedGrowth >= MIN_CALIBRATION_GROWTH_TOKENS) {
                    calibrate(modelKey, grown.toDouble() / estimatedGrowth)
                }
            }
            // Tool outputs are attached to the assistant message only after the provider has
            // reported usage for its tool-call response. They therefore are not represented in
            // that usage figure, even though the next model request includes them.
            reportedTotal.toLong() +
                estimatePostUsageToolOutputTokens(messages[usageIndex]) +
                (messages.drop(usageIndex + 1).sumOf(::estimateMessageTokens) * factor).toLong()
        } else {
            (messages.sumOf(::estimateMessageTokens) * factor).toLong()
        }
        return estimate.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * Estimates the context represented by the supplied messages without using provider usage.
     * This is required after compaction because reported usage belongs to the pre-compaction
     * request and cannot describe the synthetic summary that replaced it.
     */
    fun estimateContextTokens(messages: List<UIMessage>, modelKey: String? = null): Int = (messages
        .sumOf(::estimateMessageTokens) * factorFor(modelKey))
        .coerceAtMost(Int.MAX_VALUE.toDouble())
        .toInt()

    fun estimateMessageTokens(message: UIMessage): Long {
        val contentTokens = message.parts.sumOf(::estimatePartTokens)
        return MESSAGE_OVERHEAD_TOKENS + contentTokens
    }

    /**
     * Estimates only the execution results that were appended after provider usage was emitted.
     * Tool-call names and arguments already belong to the assistant completion represented by the
     * reported usage, so counting them here would double-count that response.
     */
    @Suppress("DEPRECATION")
    internal fun estimatePostUsageToolOutputTokens(message: UIMessage): Long =
        // Only the LAST step's results: one reply holds every step of a turn, and the reported
        // usage is the latest request's, which already carried the earlier steps' tool outputs.
        // Summing all of them double-counted a little more each step, so compaction fired far
        // below its threshold and summarized away the raw results of the task in progress. The
        // last step's calls are the trailing run of tool parts (calls end a step's output).
        message.parts.takeLastWhile { it is UIMessagePart.Tool || it is UIMessagePart.ToolResult }.sumOf { part ->
            when (part) {
                is UIMessagePart.Tool -> part.output.sumOf(::estimatePartTokens)
                is UIMessagePart.ToolResult -> estimateTextTokens(part.content.toString())
                else -> 0L
            }
        }

    /**
     * The steps of [message] before its last one. A reply's usage is its last request's, and that
     * request already carried the reply's earlier steps (their calls and results); the last step's
     * own output and results came after it. Steps are told apart as in
     * [estimatePostUsageToolOutputTokens]: a step's tool calls end it.
     */
    @Suppress("DEPRECATION")
    internal fun earlierStepTokens(message: UIMessage): Long {
        fun isTool(part: UIMessagePart) = part is UIMessagePart.Tool || part is UIMessagePart.ToolResult
        return message.parts.dropLastWhile(::isTool).dropLastWhile { !isTool(it) }.sumOf(::estimatePartTokens)
    }

    /** Selects a recent tail whose estimated size fits [targetTokens]. */
    fun chooseTailStartIndex(
        messages: List<UIMessage>,
        targetTokens: Int,
        minimumRecentMessages: Int = 4,
    ): Int {
        if (messages.size <= 1) return 0

        val minimumStart = (messages.size - minimumRecentMessages.coerceAtLeast(1))
            .coerceAtLeast(0)
        var start = messages.lastIndex
        var used = 0L
        while (start >= 0) {
            val next = estimateMessageTokens(messages[start])
            if (start < minimumStart && used + next > targetTokens) break
            used += next
            start--
        }
        return (start + 1).coerceIn(1, messages.lastIndex)
    }

    @Suppress("DEPRECATION")
    private fun estimatePartTokens(part: UIMessagePart): Long = when (part) {
        is UIMessagePart.Text -> estimateTextTokens(part.text)
        is UIMessagePart.Reasoning -> estimateTextTokens(part.reasoning)
        is UIMessagePart.Tool -> estimateTextTokens(part.toolName) +
            estimateTextTokens(part.input) + part.output.sumOf(::estimatePartTokens)
        is UIMessagePart.ServerTool -> estimateTextTokens(part.toolName) +
            estimateTextTokens(part.input.toString()) + estimateTextTokens(part.output.toString())
        is UIMessagePart.ToolCall -> estimateTextTokens(part.toolName) + estimateTextTokens(part.arguments)
        is UIMessagePart.ToolResult -> estimateTextTokens(part.toolName) +
            estimateTextTokens(part.arguments.toString()) + estimateTextTokens(part.content.toString())
        is UIMessagePart.Document -> MEDIA_PART_TOKENS + estimateTextTokens(part.fileName)
        is UIMessagePart.SubAgentResult ->
            estimateTextTokens(part.label) + estimateTextTokens(part.status) +
                estimateTextTokens(part.result.orEmpty()) + estimateTextTokens(part.error.orEmpty())
        is UIMessagePart.Image,
        is UIMessagePart.Video,
        is UIMessagePart.Audio,
        UIMessagePart.Search,
            -> MEDIA_PART_TOKENS.toLong()
    }

    // Latin-1 and Latin Extended, Greek and Cyrillic (U+0080..U+052F) run about 2.5 characters a
    // token; counting them one each read Russian text as 2.5x its size. CJK and the rest stay at
    // one a character.
    private fun estimateTextTokens(text: String): Long {
        var asciiChars = 0L
        var alphabetChars = 0L
        var otherChars = 0L
        text.forEach { char ->
            when (char.code) {
                in 0..0x7F -> asciiChars++
                in 0x80..0x52F -> alphabetChars++
                else -> otherChars++
            }
        }
        return otherChars + (alphabetChars * 2 + 4) / 5 + (asciiChars + CHARS_PER_TOKEN - 1L) / CHARS_PER_TOKEN
    }
}
