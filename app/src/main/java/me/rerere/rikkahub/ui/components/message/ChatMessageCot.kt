package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.util.fastForEachIndexed
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.subagent.isSubAgentTeamCard

/**
 * 思考步骤类型，用于分组 Reasoning、客户端 Tool 和 ServerTool
 */
sealed interface ThinkingStep {
    data class ReasoningStep(
        val reasoning: UIMessagePart.Reasoning,
    ) : ThinkingStep

    data class ToolStep(
        val tool: UIMessagePart.Tool,
    ) : ThinkingStep

    data class ServerToolStep(
        val tool: UIMessagePart.ServerTool,
    ) : ThinkingStep

    /** Text the model wrote between steps ("let me check..."), folded in with them. */
    data class NarrationStep(
        val text: UIMessagePart.Text,
    ) : ThinkingStep
}

/**
 * 消息部分块类型，用于保持渲染顺序
 */
sealed interface MessagePartBlock {
    data class ThinkingBlock(val steps: List<ThinkingStep>) : MessagePartBlock
    data class ContentBlock(val part: UIMessagePart, val index: Int) : MessagePartBlock
}

/**
 * 2026-10-10 program Phase 10 - plan step k maps to the k-th CLIENT tool round of the
 * message (ServerTool steps don't count); returns toolCallId -> round index so the
 * plan card can highlight the matching tool step.
 */
fun toolRoundIndexByCallId(blocks: List<MessagePartBlock>): Map<String, Int> {
    val map = linkedMapOf<String, Int>()
    var round = 0
    blocks.forEach { block ->
        if (block is MessagePartBlock.ThinkingBlock) {
            block.steps.forEach { step ->
                if (step is ThinkingStep.ToolStep) {
                    map[step.tool.toolCallId] = round++
                }
            }
        }
    }
    return map
}

/**
 * 将 parts 分组成 ThinkingBlock 和 ContentBlock
 * 连续的 Reasoning、客户端 Tool 和 ServerTool 会被分组到一个 ThinkingBlock 中
 *
 * With [foldNarration] (assistant messages in the chat), a turn reads as ONE answer: every
 * step of the message goes into a single block at the position of the first folded part,
 * and the short text the model wrote between steps ("let me check...", "now I'll look up...")
 * becomes [ThinkingStep.NarrationStep] inside it. Text after the last step is the answer.
 * When no text follows the last step (an answer followed by, say, a memory-save tool), the
 * last text stays the answer. Text longer than [NARRATION_MAX_CHARS] is an answer wherever it
 * stands. Images, files and skill webview cards keep their place.
 *
 * While [turnRunning], no text that is on screen folds away: the reader may be in the middle of
 * it. The steps still gather in one block (at the first step); the sentences between them fold
 * into it once, when the turn ends.
 */
fun List<UIMessagePart>.groupMessageParts(
    foldNarration: Boolean = false,
    turnRunning: Boolean = false,
): List<MessagePartBlock> {
    if (foldNarration) {
        foldedMessageParts(turnRunning)?.let { return it }
    }
    val result = mutableListOf<MessagePartBlock>()
    var currentThinkingSteps = mutableListOf<ThinkingStep>()

    fun flushThinkingSteps() {
        if (currentThinkingSteps.isNotEmpty()) {
            result.add(MessagePartBlock.ThinkingBlock(currentThinkingSteps.toList()))
            currentThinkingSteps = mutableListOf()
        }
    }

    this.fastForEachIndexed { index, part ->
        when (part) {
            is UIMessagePart.Reasoning -> {
                currentThinkingSteps.add(ThinkingStep.ReasoningStep(part))
            }

            is UIMessagePart.Tool -> if (part.isCardPart()) {
                flushThinkingSteps()
                result.add(MessagePartBlock.ContentBlock(part, index))
            } else {
                currentThinkingSteps.add(ThinkingStep.ToolStep(part))
            }

            is UIMessagePart.ServerTool -> {
                currentThinkingSteps.add(ThinkingStep.ServerToolStep(part))
            }

            else -> {
                flushThinkingSteps()
                result.add(MessagePartBlock.ContentBlock(part, index))
            }
        }
    }
    flushThinkingSteps()
    return result
}

/**
 * A tool call drawn as its own card in the reply, never folded into the steps: a chart, or a team
 * at work (an approved sub-agent dispatch; one waiting for his OK stays a step with its approval card).
 */
internal fun UIMessagePart.isCardPart(): Boolean = isChartCard() || isSubAgentTeamCard()

private fun UIMessagePart.isStep() =
    (this is UIMessagePart.Reasoning || this is UIMessagePart.Tool || this is UIMessagePart.ServerTool) && !isCardPart()

private fun UIMessagePart.Text.isSkillWebview() = metadata?.containsKey("rikkahub.webview") == true

/** Text longer than this (trimmed) is an answer, never narration folded into the steps. */
internal const val NARRATION_MAX_CHARS = 280

/** The folded layout, or null when the message has no steps (nothing to fold). */
private fun List<UIMessagePart>.foldedMessageParts(turnRunning: Boolean): List<MessagePartBlock>? {
    val lastStep = indexOfLast { it.isStep() }
    if (lastStep < 0) return null
    val answerFollows = withIndex().any { (i, part) -> i > lastStep && part is UIMessagePart.Text && part.text.isNotBlank() }
    val keptAnswer = if (answerFollows) {
        -1
    } else {
        indexOfLast { it is UIMessagePart.Text && it.text.isNotBlank() && !it.isSkillWebview() }
    }

    fun foldsAway(index: Int, part: UIMessagePart): Boolean = when {
        part.isStep() -> true
        part !is UIMessagePart.Text || part.isSkillWebview() -> false
        index >= lastStep -> false
        // Blank text between steps has nothing to show (a text part opened before a tool call).
        part.text.isBlank() -> true
        // Running: a sentence on screen stays where the reader saw it until the turn ends.
        else -> !turnRunning && index != keptAnswer && part.text.trim().length <= NARRATION_MAX_CHARS
    }

    val steps = mutableListOf<ThinkingStep>()
    this.fastForEachIndexed { index, part ->
        when {
            part is UIMessagePart.Reasoning -> steps.add(ThinkingStep.ReasoningStep(part))
            part is UIMessagePart.Tool && !part.isCardPart() -> steps.add(ThinkingStep.ToolStep(part))
            part is UIMessagePart.ServerTool -> steps.add(ThinkingStep.ServerToolStep(part))
            part is UIMessagePart.Text && foldsAway(index, part) && part.text.isNotBlank() ->
                steps.add(ThinkingStep.NarrationStep(part))
        }
    }

    val result = mutableListOf<MessagePartBlock>()
    var blockPlaced = false
    this.fastForEachIndexed { index, part ->
        if (foldsAway(index, part)) {
            if (!blockPlaced) {
                result.add(MessagePartBlock.ThinkingBlock(steps.toList()))
                blockPlaced = true
            }
        } else {
            result.add(MessagePartBlock.ContentBlock(part, index))
        }
    }
    return result
}

/**
 * True while a step (thinking or a tool) is the newest thing in the message, so its steps line
 * reads "Working". Text written between steps no longer hides that the turn is still working.
 */
fun List<UIMessagePart>.stepsAreNewest(): Boolean =
    lastOrNull { !(it is UIMessagePart.Text && it.text.isBlank()) }?.isStep() == true

/** The longest live thought the steps line carries; the line ellipsizes it further to fit. */
internal const val LIVE_THOUGHT_MAX_CHARS = 120

/** How far back from the end a live thought is looked for (thinking can run to tens of thousands of characters). */
private const val LIVE_THOUGHT_SCAN = 2_000

/**
 * What the model is thinking right now, for a running steps line: the last finished sentence of the
 * newest step when that step is thinking, ellipsized. Null when the newest step is not thinking or no
 * sentence has ended yet. It changes once per sentence, not with every word, so the line stays calm.
 */
fun List<ThinkingStep>.liveThought(maxChars: Int = LIVE_THOUGHT_MAX_CHARS): String? {
    val reasoning = (lastOrNull() as? ThinkingStep.ReasoningStep)?.reasoning ?: return null
    return lastSentence(reasoning.reasoning, finished = reasoning.finishedAt != null, maxChars = maxChars)
}

/**
 * The last sentence of [text] that has been written out (a sentence end followed by more text, or a
 * line break), cleaned of Markdown marks and cut to [maxChars]. When [finished], the end of the text
 * ends a sentence too. Null when no sentence with words has ended.
 */
internal fun lastSentence(text: String, finished: Boolean, maxChars: Int = LIVE_THOUGHT_MAX_CHARS): String? {
    val floor = (text.length - LIVE_THOUGHT_SCAN).coerceAtLeast(0)
    var end = if (finished) text.length else -1
    if (end < 0) {
        var i = text.length - 1
        while (i >= floor && end < 0) {
            if (endsSentence(text, i)) end = i + 1
            i--
        }
        if (end < 0) return null
    }
    while (end > floor) {
        var start = floor
        var j = end - 2
        while (j >= floor) {
            if (endsSentence(text, j)) {
                start = j + 1
                break
            }
            j--
        }
        val sentence = cleanThought(text.substring(start, end))
        if (sentence.any { it.isLetterOrDigit() }) {
            return if (sentence.length <= maxChars) sentence else sentence.take(maxChars - 1).trimEnd() + "…"
        }
        end = start
    }
    return null
}

private const val SENTENCE_ENDS = ".!?"
private const val WIDE_SENTENCE_ENDS = "。！？"

/** Whether a sentence ends at [i]: a line break, a full-width end, or `. ! ?` with a space after it. */
private fun endsSentence(text: String, i: Int): Boolean {
    val c = text[i]
    return c == '\n' || c in WIDE_SENTENCE_ENDS ||
        (c in SENTENCE_ENDS && i + 1 < text.length && text[i + 1].isWhitespace())
}

/** One line of plain words: no emphasis, code or heading marks, no list marker, single spaces. */
private fun cleanThought(raw: String): String {
    val out = StringBuilder(raw.length)
    for (c in raw) {
        when {
            c == '*' || c == '`' || c == '#' -> Unit
            c.isWhitespace() -> if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
            else -> out.append(c)
        }
    }
    var line = out.toString().trim()
    val marker = line.indexOf(' ')
    if (marker in 1..4) {
        val head = line.substring(0, marker)
        val isMarker = head == "-" || head == "•" || head == ">" || head == "+" ||
            (head.dropLast(1).all { it.isDigit() } && (head.endsWith('.') || head.endsWith(')')) && head.length > 1)
        if (isMarker) line = line.substring(marker + 1).trimStart()
    }
    return line
}

/** A block as drawn; [shown] is false for text that folded into the steps when its turn ended. */
data class DrawnBlock(val block: MessagePartBlock, val shown: Boolean = true)

/**
 * The blocks to draw once a turn has ended: [settled] in the order the reader last saw them
 * ([running] is the layout while the turn ran), with each text that folded into the steps kept in
 * its place as not shown, so it can shrink away instead of vanishing and the blocks after it keep
 * their slots. Falls back to [settled] as-is when the two layouts do not line up.
 */
fun drawnBlocks(running: List<MessagePartBlock>?, settled: List<MessagePartBlock>): List<DrawnBlock> {
    val plain = settled.map { DrawnBlock(it) }
    if (running == null) return plain
    val settledContent = settled.filterIsInstance<MessagePartBlock.ContentBlock>().associateBy { it.index }
    val settledThinking = settled.filterIsInstance<MessagePartBlock.ThinkingBlock>()
    var thinkingUsed = 0
    val merged = ArrayList<DrawnBlock>(running.size)
    for (block in running) {
        when (block) {
            is MessagePartBlock.ContentBlock -> {
                val now = settledContent[block.index]
                when {
                    now != null -> merged.add(DrawnBlock(now))
                    block.part is UIMessagePart.Text -> merged.add(DrawnBlock(block, shown = false))
                    else -> return plain
                }
            }

            is MessagePartBlock.ThinkingBlock -> {
                val now = settledThinking.getOrNull(thinkingUsed++) ?: return plain
                merged.add(DrawnBlock(now))
            }
        }
    }
    val shown = merged.filter { it.shown }
    val sameOrder = shown.size == settled.size && shown.indices.all { shown[it].block === settled[it] }
    return if (sameOrder) merged else plain
}
