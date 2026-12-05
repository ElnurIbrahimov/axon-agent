package me.rerere.rikkahub.subagent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.PlanStatus
import me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.parseUpdatePlan
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomVisibility

/**
 * Batch 4 Team - one sub-agent run as the screen shows it while it works: the in-chat team card
 * reads it by [parentToolCallId], the drawer roster by [agentId]. Published by [SubAgentEngine]
 * from the child chat (sampled), kept a while after the run ends so a finished card still reads.
 */
data class MemberLive(
    val runId: String,
    val teamId: String? = null,
    val parentToolCallId: String? = null,
    val parentConversationId: String? = null,
    val childConversationId: String? = null,
    val agentId: String? = null,
    val agentName: String,
    val state: MemberState,
    /**
     * What it is doing now. While [state] is [MemberState.TOOL] this is the running tool's name
     * (e.g. `search_web`): the UI words it in the owner's language with `roomPhaseText(state,
     * activity)` ("Searching the web"). Null = nothing to say.
     */
    val activity: String? = null,
    val planDone: Int? = null,
    val planTotal: Int? = null,
    val steps: Int = 0,
    /** The last words it wrote (a line or two). */
    val tail: String = "",
    val tokens: Long = 0,
    val costUsd: Double? = null,
    val searches: Int = 0,
    val sourcesRead: Int = 0,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
)

/** The live state of every sub-agent run, by run id. */
object SubAgentLive {
    /** A finished run stays readable this long, so a finished card still reads. */
    const val KEEP_FINISHED_MS = 10 * 60_000L

    /** How often the engine samples a working child chat. */
    const val SAMPLE_MS = 300L

    private val state = MutableStateFlow<Map<String, MemberLive>>(emptyMap())
    val members: StateFlow<Map<String, MemberLive>> = state.asStateFlow()

    fun publish(member: MemberLive) = state.update { current ->
        pruned(current, System.currentTimeMillis()) + (member.runId to member)
    }

    fun remove(runId: String) = state.update { it - runId }

    /** The runs started by one dispatch call, in start order. */
    fun ofToolCall(members: Map<String, MemberLive>, toolCallId: String): List<MemberLive> =
        members.values.filter { it.parentToolCallId == toolCallId }.sortedBy { it.startedAtMs }

    /** One roster entry's runs, newest first. */
    fun ofAgent(members: Map<String, MemberLive>, agentId: String): List<MemberLive> =
        members.values.filter { it.agentId == agentId }.sortedByDescending { it.startedAtMs }

    /** Drops the runs that ended more than [KEEP_FINISHED_MS] ago; working ones always stay. */
    internal fun pruned(members: Map<String, MemberLive>, nowMs: Long): Map<String, MemberLive> =
        members.filterValues { member ->
            val ended = member.endedAtMs ?: return@filterValues true
            nowMs - ended <= KEEP_FINISHED_MS
        }
}

/**
 * A child chat's messages, as the card shows them. Pure: the engine samples the child and feeds
 * the result here, so every field is testable without a running chat.
 */
internal object SubAgentLiveReducer {

    /** About two lines of the card. */
    private const val TAIL_CHARS = 160

    /**
     * [base] carries what was fixed at dispatch (ids, name, start). [status] is the run's own;
     * [queued] = it waits for a free slot. [reportedTokens] are the loop's own count for this
     * child (exact mid-turn; a message's usage only holds its current step).
     */
    fun reduce(
        base: MemberLive,
        messages: List<UIMessage>,
        status: SubAgentStatus,
        queued: Boolean = false,
        reportedTokens: Long = 0,
        costUsd: Double? = null,
        nowMs: Long,
    ): MemberLive {
        val replies = messages.filter { it.role == MessageRole.ASSISTANT }
        val evidence = SubAgentEvidence.of(messages)
        val (state, tool) = stateOf(status, queued, replies)
        val plan = latestPlan(replies)
        val terminal = status != SubAgentStatus.PENDING && status != SubAgentStatus.RUNNING
        return base.copy(
            state = state,
            activity = tool.takeIf { state == MemberState.TOOL },
            planDone = plan?.statuses?.count { it == PlanStatus.DONE },
            planTotal = plan?.steps?.size,
            steps = replies.sumOf { reply -> reply.getTools().count { it.isExecuted && it.toolName != UPDATE_PLAN_TOOL_NAME } },
            tail = tailOf(replies),
            tokens = maxOf(usageTokens(messages), reportedTokens),
            costUsd = costUsd ?: base.costUsd,
            searches = evidence.searches,
            sourcesRead = evidence.sourcesRead,
            endedAtMs = if (terminal) base.endedAtMs ?: nowMs else null,
        )
    }

    private fun stateOf(status: SubAgentStatus, queued: Boolean, replies: List<UIMessage>): Pair<MemberState, String?> =
        when (status) {
            SubAgentStatus.SUCCEEDED -> MemberState.DONE to null
            SubAgentStatus.FAILED, SubAgentStatus.TIMED_OUT -> MemberState.FAILED to null
            SubAgentStatus.CANCELLED -> MemberState.STOPPED to null
            SubAgentStatus.PENDING, SubAgentStatus.RUNNING -> when {
                queued -> MemberState.QUEUED to null
                replies.isEmpty() -> MemberState.THINKING to null
                else -> RoomVisibility.phaseOf(listOf(replies.last()), mayPass = false)
            }
        }

    /** The model's own task list: its latest readable `update_plan`. */
    private fun latestPlan(replies: List<UIMessage>): me.rerere.ai.ui.UIMessageAnnotation.Plan? =
        replies.asReversed().asSequence()
            .flatMap { reply -> reply.getTools().asReversed().asSequence() }
            .filter { it.toolName == UPDATE_PLAN_TOOL_NAME }
            .mapNotNull { call -> parseUpdatePlan(call.inputAsJson()) }
            .firstOrNull()

    private fun tailOf(replies: List<UIMessage>): String {
        val text = replies.lastOrNull()?.parts
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString(" ") { it.text }
            .orEmpty()
        val flat = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        return if (flat.length <= TAIL_CHARS) flat else "…" + flat.takeLast(TAIL_CHARS).trimStart()
    }

    private fun usageTokens(messages: List<UIMessage>): Long = messages.sumOf { message ->
        val usage = message.usage ?: return@sumOf 0L
        (usage.totalTokens.takeIf { it > 0 } ?: (usage.promptTokens + usage.completionTokens)).toLong()
    }
}
