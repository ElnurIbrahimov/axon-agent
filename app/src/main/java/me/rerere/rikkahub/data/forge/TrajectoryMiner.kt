package me.rerere.rikkahub.data.forge

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.isRefusal
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.ai.toolOutputIsError
import me.rerere.rikkahub.data.model.Conversation

/**
 * Phase 2 - the foundry learns from what WORKED. A turn is one user request and the agent's
 * answer to it: the tools it called in order, whether anything failed, whether the owner had
 * to redo or correct it. Repeated successful turns with the same tool sequence are the
 * procedures worth turning into skills. Pure (no IO): the engine loads the conversations.
 */
@Serializable
data class TurnView(
    val conversationId: String,
    val request: String,
    /** Tool names in call order, meta tools left out. */
    val tools: List<String>,
    val toolCalls: Int,
    /** A tool errored or was blocked, or the turn ended on a forced stop. */
    val failed: Boolean,
    /** The owner regenerated the answer or the next message corrected it. */
    val corrected: Boolean,
    /** Skills the agent loaded with use_skill during the turn. */
    val skillsUsed: List<String> = emptyList(),
    val atMs: Long = 0L,
    /** His next message, when it read as a correction ([isCorrection]); null otherwise. */
    val correction: String? = null,
    /** The model of the last answer in the turn (a model id), when it carried one. */
    val modelId: String? = null,
)

/** A repeated, successful procedure: the foundry's raw material for a new skill. */
@Serializable
data class SkillCandidate(
    val signature: List<String>,
    val examples: List<TurnView>,
    /** Tool calls the skill would shorten, summed over the occurrences. */
    val stepsSaved: Int,
) {
    val count: Int get() = examples.size
}

/** Tools that orchestrate rather than do the work; they never define a procedure. */
internal val META_TOOLS = setOf(
    "use_skill", "skill_get_content", "tool_search", "ask_user", "think", "todo_write", "update_plan",
    "memory_search", "memory_add", "memory_update", "memory_delete", "recall_memory",
)

private val FORCED_STOPS = setOf("max_steps", "loop_guard", "tool_errors", "turn_budget")

/** How much of his correcting message a turn keeps. */
private const val CORRECTION_MAX = 300

private val CORRECTION_CUES = listOf(
    "no,", "no ", "nope", "wrong", "that's not", "thats not", "not what i", "didn't work", "didnt work",
    "doesn't work", "doesnt work", "try again", "you forgot", "incorrect", "stop", "undo",
)

/**
 * Russian and Azerbaijani openings that correct the answer before, folded ([foldForMatch]) so
 * "səhv" also matches "sehv". Each must end a word: "yoxla" (check) and "не только" are not one.
 */
private val CORRECTION_CUES_RU_AZ = listOf(
    "нет,", "не так", "неправильно", "не то", "опять", "ошибка",
    "yox", "səhv", "düz deyil", "elə yox", "yenə",
).map(::foldForMatch)

/** True when [next] reads as the owner correcting the answer before it. */
internal fun isCorrection(next: String?): Boolean {
    val text = next?.trim()?.lowercase() ?: return false
    if (text.isEmpty()) return false
    if (CORRECTION_CUES.any { text.startsWith(it) }) return true
    val folded = foldForMatch(text)
    return CORRECTION_CUES_RU_AZ.any { cue -> folded.startsWith(cue) && endsWord(folded, cue.length) }
}

/** True when [text] has no word running on at [end] (a cue ending in punctuation always ends one). */
private fun endsWord(text: String, end: Int): Boolean =
    end >= text.length || !text[end].isLetterOrDigit() || !text[end - 1].isLetterOrDigit()

private val json = Json { ignoreUnknownKeys = true }

/** The skill a use_skill call loaded; null for unparseable input (the call failed anyway). */
private fun skillNameOf(tool: UIMessagePart.Tool): String? = try {
    (json.parseToJsonElement(tool.input) as? JsonObject)?.get("name")?.let { (it as? JsonPrimitive)?.content }
} catch (_: IllegalArgumentException) {
    null
}

/** The turns of one conversation along its selected branch. */
fun turnsOf(conversation: Conversation): List<TurnView> {
    val nodes = conversation.messageNodes
    val turns = mutableListOf<TurnView>()
    var i = 0
    while (i < nodes.size) {
        val node = nodes[i]
        val message = node.messages.getOrNull(node.selectIndex)
        if (message == null || message.role != MessageRole.USER) {
            i++
            continue
        }
        val request = message.toText().trim()
        var j = i + 1
        val tools = mutableListOf<UIMessagePart.Tool>()
        var forced = false
        var regenerated = false
        var answerModel: String? = null
        while (j < nodes.size) {
            val answerNode = nodes[j]
            val answer = answerNode.messages.getOrNull(answerNode.selectIndex) ?: break
            if (answer.role == MessageRole.USER) break
            if (answer.role == MessageRole.ASSISTANT) {
                tools += answer.getTools()
                if (answer.stopReason in FORCED_STOPS) forced = true
                if (answerNode.messages.size > 1) regenerated = true
                answer.modelId?.let { answerModel = it.toString() }
            }
            j++
        }
        val next = nodes.getOrNull(j)?.let { it.messages.getOrNull(it.selectIndex) }?.takeIf { it.role == MessageRole.USER }
        val nextText = next?.toText()
        val correctedInWords = isCorrection(nextText)
        val working = tools.filter { it.toolName !in META_TOOLS }
        val failed = forced || tools.any { tool ->
            // The app's own cut-offs (interrupted, failed, truncated) carry an error output but
            // are not the tool failing; only a refusal is.
            when (val state = tool.approvalState) {
                is ToolApprovalState.Denied -> state.isRefusal
                else -> tool.isExecuted && toolOutputIsError(tool.output)
            }
        }
        if (request.isNotEmpty()) {
            turns += TurnView(
                conversationId = conversation.id.toString(),
                request = request.take(600),
                tools = working.map { it.toolName },
                toolCalls = working.size,
                failed = failed,
                corrected = regenerated || correctedInWords,
                skillsUsed = tools.filter { it.toolName == "use_skill" }.mapNotNull(::skillNameOf).distinct(),
                atMs = message.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds(),
                correction = nextText?.trim()?.take(CORRECTION_MAX)?.takeIf { correctedInWords },
                modelId = answerModel,
            )
        }
        i = j
    }
    return turns
}

/** The procedure a turn followed: its distinct tools in first-use order. */
internal fun signatureOf(turn: TurnView): List<String> = turn.tools.distinct()

private val STOPWORDS = setOf(
    "the", "a", "an", "and", "or", "to", "of", "in", "on", "for", "with", "me", "my", "i", "it", "is",
    "this", "that", "please", "can", "you", "could", "would", "what", "how", "do", "be", "at", "from",
)

internal fun requestWords(request: String): Set<String> =
    request.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 2 && it !in STOPWORDS }.toSet()

internal fun jaccard(a: Set<String>, b: Set<String>): Double =
    if (a.isEmpty() && b.isEmpty()) 0.0 else (a intersect b).size.toDouble() / (a union b).size

/**
 * Repeated successful procedures. A turn counts when it called at least [minTools] distinct
 * working tools, nothing failed, the owner did not correct it, and no skill already drove it.
 * Turns group by procedure, then by request similarity inside it (greedy, Jaccard over the
 * request's words); a group seen [minOccurrences] or more times is a candidate. Ranked by the
 * tool calls a skill would save.
 */
fun mineTrajectories(
    turns: List<TurnView>,
    minOccurrences: Int = 3,
    minTools: Int = 2,
    similarity: Double = 0.2,
    limit: Int = 5,
): List<SkillCandidate> {
    val good = turns.filter { !it.failed && !it.corrected && it.skillsUsed.isEmpty() && signatureOf(it).size >= minTools }
    val candidates = mutableListOf<SkillCandidate>()
    good.groupBy(::signatureOf).forEach { (signature, group) ->
        if (group.size < minOccurrences) return@forEach
        val clusters = mutableListOf<MutableList<TurnView>>()
        group.forEach { turn ->
            val words = requestWords(turn.request)
            val home = clusters.firstOrNull { cluster ->
                cluster.any { jaccard(requestWords(it.request), words) >= similarity }
            }
            if (home != null) home += turn else clusters += mutableListOf(turn)
        }
        clusters.filter { it.size >= minOccurrences }.forEach { cluster ->
            candidates += SkillCandidate(
                signature = signature,
                examples = cluster.take(8),
                stepsSaved = cluster.sumOf { it.toolCalls },
            )
        }
    }
    return candidates.sortedByDescending { it.stepsSaved }.take(limit)
}

/** How a skill fared in real use: the self-improvement signal. */
@Serializable
data class SkillUsage(
    val skill: String,
    val uses: Int,
    val successes: Int,
    val failures: List<TurnView>,
) {
    val successRate: Double get() = if (uses == 0) 1.0 else successes.toDouble() / uses
}

/** Per-skill outcomes of the turns that loaded the skill. */
fun skillUsage(turns: List<TurnView>): Map<String, SkillUsage> =
    turns.flatMap { turn -> turn.skillsUsed.map { it to turn } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (skill, used) ->
            val bad = used.filter { it.failed || it.corrected }
            SkillUsage(skill = skill, uses = used.size, successes = used.size - bad.size, failures = bad.take(5))
        }
