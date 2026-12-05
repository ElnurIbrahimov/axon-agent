package me.rerere.rikkahub.workflow.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Single action in a workflow. Identical wire shape to scheduled-jobs direct-mode actions —
 * we reuse [me.rerere.rikkahub.service.DirectModeActionRunner] for execution.
 */
/** The scheduling primitive's tool name (not a registry tool). */
const val WAIT_ACTION_TOOL = "wait"

/**
 * The create-time approval for a workflow RECORDED from a demonstration.
 *
 * Teach-by-demonstration was dead on arrival: the compiler emits `launch_app`, `click_node`,
 * `set_text` and `scroll`, and all four are UNATTENDED_FORBIDDEN, so every recorded workflow failed
 * at action 0 with `unattended_forbidden`. The recorder and compiler were real and tested - only the
 * emitted strings were ever asserted, never a run.
 *
 * This keeps the refusal default and adds the one thing the old model lacked: the grant the user
 * gave at save time, bound to the EXACT action list they reviewed. [actionsHash] hashes that list,
 * so editing any action, argument or order invalidates the grant and the workflow falls back to the
 * unattended refusal. [tools] is restricted to the recorded tools - a grant can never be widened to
 * shell, remote execution or secrets.
 */
@Serializable
data class RecordedGrant(
    /** Tool names the user approved; every one must be in RECORDED_GRANTABLE. */
    val tools: List<String>,
    /** Hash of the compiled action list this grant was issued for. */
    val actionsHash: String,
)

/**
 * Stable hash of an action list: tool + args + order. Binds a [RecordedGrant] to the exact sequence
 * the user approved. Pure, so the binding is unit-testable without the engine.
 */
fun recordedActionsHash(actions: List<WorkflowAction>): String {
    val canonical = actions.joinToString("\u0001") { action ->
        // Loops, conditions, retries and error handling change what a step does, so they are
        // bound too - but only when set, so a plain recording keeps the hash it was granted under.
        val extras = listOfNotNull(
            action.condition?.let { "when=$it" },
            action.forEach?.let { "for_each=$it" },
            action.retry.takeIf { it != 0 }?.let { "retry=$it" },
            action.onError?.let { "on_error=$it" },
            action.timeoutSeconds.takeIf { it != 60 }?.let { "timeout=$it" },
        )
        action.tool + "\u0002" + action.args.toString() +
            if (extras.isEmpty()) "" else "\u0003" + extras.joinToString("\u0004")
    }
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
    return digest.take(16).joinToString("") { "%02x".format(it) }
}

@Serializable
data class WorkflowAction(
    /** Tool name from the existing tool registry, or [WAIT_ACTION_TOOL] for a pause. */
    val tool: String,
    /** JSON args matching what the LLM would emit in a chat tool call. */
    val args: JsonObject,
    /** Per-action timeout, 1..600s. Default 60. Ignored by the wait primitive. */
    val timeoutSeconds: Int = 60,
    /** Retry count for transient failures (clamped 0..3 by the runner). */
    val retry: Int = 0,
    /** "continue" keeps the run going after the last attempt fails. */
    val onError: String? = null,
    /** Phase 3 - names the step's output so later steps can read `{{steps.<id>...}}`. */
    val id: String? = null,
    /** Phase 3 - `when`: the step runs only if this condition holds (see evaluateCondition). */
    val condition: String? = null,
    /** Phase 3 - `for_each`: a `{{...}}` list; the step runs once per element (`{{item}}`). */
    val forEach: String? = null,
)

/**
 * Outcome of one workflow fire.
 *  - SUCCESS / FAILED — actually ran
 *  - SKIPPED_CONDITIONS — at least one condition evaluated false
 *  - SKIPPED_COOLDOWN — fired inside cooldown window
 *  - SKIPPED_DAILY_CAP — daily cap reached
 *  - SKIPPED_DISABLED — workflow toggle was off when trigger arrived (race-cleanup)
 */
enum class WorkflowRunStatus {
    /**
     * The row is written BEFORE the action sequence so a process
     * kill mid-run is visible in history; the boot sweep flips leftovers to FAILED
     * (process_lost) instead of leaving a run invisible forever.
     */
    RUNNING,
    SUCCESS,
    FAILED,

    /** SOTA plan 5.1 - the user stopped the run from the Operate HUD. */
    ABORTED,
    SKIPPED_CONDITIONS,
    SKIPPED_COOLDOWN,
    SKIPPED_DAILY_CAP,
    SKIPPED_DISABLED,
    /** The global automation pause covered this fire. */
    SKIPPED_PAUSED,
    /** The user's quiet window covered this fire. */
    SKIPPED_QUIET,
}

/**
 * The full workflow definition the LLM authors. The server stores [definitionJson] in Room
 * as the source of truth and parses to this shape on every read; that way new fields can
 * be added without an Entity migration as long as defaults are sensible.
 */
@Serializable
data class WorkflowDefinition(
    val id: String,
    val name: String,
    val description: String? = null,
    val enabled: Boolean = true,
    val trigger: TriggerSpec,
    val conditions: List<ConditionSpec> = emptyList(),
    val actions: List<WorkflowAction>,
    /** Minimum gap between two consecutive fires in seconds. 0 = no cooldown. */
    val cooldownSeconds: Int = 0,
    /** Max successful+failed fires per local-day. null = unlimited. */
    val maxRunsPerDay: Int? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    /**
     * Stability fix (2026-05-07 audit) — UUID of the assistant that authored the workflow.
     * The engine resolves the runtime tool surface from THIS specific assistant at fire
     * time. If null (legacy rows pre-fix), the engine falls back to the previous
     * "any assistant with the Workflows toggle on" heuristic with a Log.w. New workflows
     * always have this set via the ToolInvocationContext propagation in workflow_create.
     */
    val authoringAssistantId: String? = null,
    /**
     * The create-time approval for a workflow recorded from a
     * demonstration. Null for authored workflows, which keep the unattended refusal.
     */
    val recordedGrant: RecordedGrant? = null,
)

/**
 * One row of fire history.
 */
@Serializable
data class WorkflowRun(
    val rowId: Long,
    val workflowId: String,
    val firedAtMs: Long,
    val status: WorkflowRunStatus,
    val durationMs: Long,
    val errorMessage: String?,
)

object WorkflowConstants {
    const val MAX_NAME_LENGTH = 80
    const val MAX_DESCRIPTION_LENGTH = 500
    const val MAX_ACTIONS = 32
    const val MIN_ACTION_TIMEOUT_S = 1
    const val MAX_ACTION_TIMEOUT_S = 600
    const val MAX_COOLDOWN_S = 24 * 60 * 60 // 24h
    const val MAX_RUNS_PER_DAY_FLOOR = 1
    const val MAX_RUNS_PER_DAY_CEIL = 1000
    const val MIN_GEOFENCE_RADIUS_M = 50
    const val MAX_GEOFENCE_RADIUS_M = 5000
    const val MAX_RUNS_HISTORY = 100
    const val MAX_ERROR_LENGTH = 500
}
