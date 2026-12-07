package me.rerere.rikkahub.subagent

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/**
 * Phase 11 — sub-agent run record. Lives in [SubAgentRegistry]'s in-memory map for the
 * lifetime of the app process. Persistence intentionally out of scope for v1: spec says
 * "Background sub-agents survive only as long as the parent process is alive" and
 * documents that user-visibly. WorkManager-backed persistence is a v2 concern.
 *
 * The run is FROZEN once it reaches a terminal status. Mutations are done by replacing
 * the entry in the registry's StateFlow rather than mutating in place.
 */
@Serializable
data class SubAgentRun(
    val id: String,
    val parentChatId: String?,         // the parent assistant chat that dispatched this — used for /stop cascade
    val parentAssistantId: String,
    val label: String,
    val task: String,
    val modelId: String?,              // null = inherited from parent
    val tools: List<String>?,          // null = inherited from parent
    val runInBackground: Boolean,
    val noResult: Boolean = false,   // #78/#79: suppress result text from encodeRun/parent notification
    val timeoutSeconds: Int,
    val maxTrips: Int,
    val status: SubAgentStatus,
    val result: String? = null,
    val error: String? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val tripCount: Int = 0,
    /** Batch 4 Team: the team this run belongs to (the dispatch call's id); null = a lone run. */
    val teamId: String? = null,
    /** The roster entry ([SubAgentProfile.id]) this run is, when it is one. */
    val agentId: String? = null,
    /** The child chat the run works in (its read-only transcript). */
    val childConversationId: String? = null,
    /** The parent's tool call that started it (the in-chat team card follows it). */
    val parentToolCallId: String? = null,
)

@Serializable
enum class SubAgentStatus {
    PENDING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    TIMED_OUT,
    CANCELLED,
}

object SubAgentDefaults {
    const val DEFAULT_TIMEOUT_SECONDS = 300
    const val MAX_TIMEOUT_SECONDS = 1800
    const val DEFAULT_MAX_TRIPS = 12
    const val MAX_MAX_TRIPS = 30
    const val MAX_LABEL_LENGTH = 60
    const val GLOBAL_CONCURRENCY_CAP = 30
    const val MIN_PER_ASSISTANT_CAP = 1
    const val MAX_PER_ASSISTANT_CAP = 8
    const val REGISTRY_LRU_CAP = 50

    /**
     * Aggregate daily token budget across all sub-agent runs
     * (input+output tokens, read back from the ledger metadata). Sub-agents are the most
     * expensive autonomous path (each runs a full tool loop), so a runaway fan-out must
     * stop at a budget instead of only at a concurrency cap.
     */
    const val DAILY_TOKEN_BUDGET = 5_000_000L

    /**
     * Aggregate daily money limit in USD across all sub-agent runs on models paid per token. A
     * sign-in (Codex, Grok, Gemini) or a model on the phone counts toward [DAILY_TOKEN_BUDGET]
     * only ([SubAgentBudget.paysPerToken]).
     */
    const val DAILY_USD_BUDGET = 3.0

    /**
     * Foreground dispatch waits this long for a concurrency slot instead of failing fast.
     * A foreground dispatch past the cap (background runs still going) queues behind them;
     * ten minutes covers the runs ahead of it (the caller waits for the result anyway).
     */
    const val ADMISSION_WAIT_FOREGROUND_MS = 600_000L

    /** Background dispatch gets a short wait: the caller expects an immediate ack. */
    const val ADMISSION_WAIT_BACKGROUND_MS = 5_000L

    /** Poll interval while waiting for an admission slot. */
    const val ADMISSION_POLL_MS = 250L

    /** Default system prompt used when the assistant's per-sub-agent prompt is empty. */
    val DEFAULT_SYSTEM_PROMPT = """
        You are a focused sub-agent dispatched by a parent assistant to complete a single
        task and return a concise summary.

        Rules:
        - Stay tightly scoped to the task you were given. Do not expand scope.
        - Use tools to gather facts before answering when accuracy matters.
        - Return a clear, structured final summary as your last message — that summary is
          what the parent will see. Aim for 100-500 words unless the task asks otherwise.
        - If the task is impossible, return a single short paragraph explaining why.
        - Do not ask the parent for clarification — make the best judgment call you can
          and proceed.
    """.trimIndent()
}

@Serializable
data class SubAgentRequest(
    val task: String,
    val modelId: String? = null,
    /**
     * #36: name of a configured [SubAgentProfile], resolved case-insensitively by
     * [SubAgentProfileResolver]. `modelId` above wins over the profile's model when both are
     * given; see [SubAgentEngine.executeRun].
     */
    val agentName: String? = null,
    val systemPrompt: String? = null,
    val tools: List<String>? = null,
    val runInBackground: Boolean = false,
    val noResult: Boolean = false,
    val timeoutSeconds: Int = SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS,
    val maxTrips: Int = SubAgentDefaults.DEFAULT_MAX_TRIPS,
    val label: String? = null,
    /** Batch 4 Team: the roster entry ([SubAgentProfile.id]) resolved for this request. */
    val agentId: String? = null,
)

object SubAgentRequestValidator {

    sealed class Result {
        data class Ok(val request: SubAgentRequest) : Result()
        data class Reject(val error: String, val detail: String) : Result()
    }

    fun validate(request: SubAgentRequest): Result {
        val task = request.task.trim()
        if (task.isEmpty()) {
            return Result.Reject("invalid_task", "task is required and may not be blank")
        }
        if (request.timeoutSeconds < 1) {
            return Result.Reject(
                "invalid_timeout",
                "timeout_seconds must be at least 1; got ${request.timeoutSeconds}"
            )
        }
        if (request.timeoutSeconds > SubAgentDefaults.MAX_TIMEOUT_SECONDS) {
            return Result.Reject(
                "invalid_timeout",
                "timeout_seconds exceeds max ${SubAgentDefaults.MAX_TIMEOUT_SECONDS}; got ${request.timeoutSeconds}"
            )
        }
        if (request.maxTrips < 1) {
            return Result.Reject(
                "invalid_max_trips",
                "max_trips must be at least 1; got ${request.maxTrips}"
            )
        }
        if (request.maxTrips > SubAgentDefaults.MAX_MAX_TRIPS) {
            return Result.Reject(
                "invalid_max_trips",
                "max_trips exceeds max ${SubAgentDefaults.MAX_MAX_TRIPS}; got ${request.maxTrips}"
            )
        }
        request.label?.let {
            if (it.length > SubAgentDefaults.MAX_LABEL_LENGTH) {
                return Result.Reject(
                    "invalid_label",
                    "label exceeds ${SubAgentDefaults.MAX_LABEL_LENGTH} chars; got ${it.length}"
                )
            }
        }
        return Result.Ok(request.copy(task = task))
    }
}

/**
 * #36: a named, reusable sub-agent configuration - a name, description, custom system
 * prompt and model, defined once in settings so the dispatching model can pick a specialist by
 * NAME instead of memorizing a model uuid. Resolved by [SubAgentProfileResolver]. `modelId` null
 * means the profile itself defers to the parent's model, mirroring the "null = inherit"
 * convention already used by [SubAgentRequest.modelId].
 */
@Serializable
data class SubAgentProfile(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val description: String = "",
    val systemPrompt: String = "",
    val modelId: Uuid? = null,
    val enabled: Boolean = true,
    // ---- Batch 4 Team: every field defaulted, so older JSON decodes unchanged ----
    /** Run AS this assistant (its instructions, model, tools and memory) instead of the fields here. */
    val linkedAssistantId: Uuid? = null,
    /** An emoji for the roster row; null = the name's initial on a monogram. */
    val avatar: String? = null,
    /** An AgentColors kiln name; null = picked from the name. */
    val accent: String? = null,
    /** Ability tool names; null = the safe narrow default. Only tools that can run unattended. */
    val tools: List<String>? = null,
    /** His grant: plain GET web reads for this agent's runs. */
    val readsWeb: Boolean = false,
    /** "none" | "shared" | "own" (own needs [linkedAssistantId]). A String for decode safety. */
    val memory: String = "none",
    val maxTrips: Int? = null,
    val timeoutSeconds: Int? = null,
    val maxTokensPerRun: Int? = null,
    /** False: only when he @mentions it; the main agent never sends it work on its own. */
    val autoDelegate: Boolean = true,
    /** "Teach": short lessons from his corrections, oldest first, at most 10; part of its instructions. */
    val lessons: List<String> = emptyList(),
    /** Its sculpture (form, finish, variant); null = a legacy emoji or the look its name grows. */
    val look: TeammateLook? = null,
    /** An uploaded picture (a local file uri); shown instead of the sculpture. */
    val image: String? = null,
)
