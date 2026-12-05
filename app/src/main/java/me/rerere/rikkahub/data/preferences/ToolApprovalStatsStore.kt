package me.rerere.rikkahub.data.preferences

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.utils.JsonInstant

private val Context.toolApprovalStatsDataStore by preferencesDataStore(name = "tool_approval_stats")

/** One tool's lifetime decision tallies. Counts only — no conversation content. */
@Serializable
data class ApprovalStatEntry(
    val tool: String,
    val approvedOnce: Int = 0,
    val approvedChat: Int = 0,
    val approvedAlways: Int = 0,
    val denied: Int = 0,
    val lastDecisionAtMs: Long = 0L,
    /** Set by "Not now" — hides the suggestion for [APPROVAL_SUGGESTION_SNOOZE_MS]. */
    val dismissedAtMs: Long? = null,
)

@Serializable
data class ApprovalStatsState(
    val entries: Map<String, ApprovalStatEntry> = emptyMap(),
)

/** 30-day snooze after "Not now"; the dismissal is advisory only. */
internal const val APPROVAL_SUGGESTION_SNOOZE_MS = 30L * 24 * 60 * 60 * 1000
/** How many "once"/"chat" approvals make a tool worth suggesting. */
internal const val APPROVAL_SUGGESTION_THRESHOLD = 5
/** Upper bound on suggestions rendered at once. */
internal const val APPROVAL_SUGGESTION_CAP = 3
/** Entry-count bound so the store cannot grow forever. */
internal const val APPROVAL_STATS_MAX_ENTRIES = 300

/**
 * Pure: fold one decision into the state. [scope] is the approval scope name
 * ("Once" / "ChatScope" / "Always") when approved; null on a deny. A denial after a
 * previous grant keeps both counts — the suggestion rule reads them together.
 */
internal fun recordDecision(
    state: ApprovalStatsState,
    tool: String,
    approved: Boolean,
    scope: String?,
    nowMs: Long,
): ApprovalStatsState {
    val prev = state.entries[tool] ?: ApprovalStatEntry(tool)
    val next = when {
        !approved -> prev.copy(denied = prev.denied + 1, lastDecisionAtMs = nowMs)
        scope == "Always" -> prev.copy(approvedAlways = prev.approvedAlways + 1, lastDecisionAtMs = nowMs)
        scope == "ChatScope" -> prev.copy(approvedChat = prev.approvedChat + 1, lastDecisionAtMs = nowMs)
        else -> prev.copy(approvedOnce = prev.approvedOnce + 1, lastDecisionAtMs = nowMs)
    }
    val entries = state.entries.toMutableMap().apply { put(tool, next) }
    val bounded = if (entries.size > APPROVAL_STATS_MAX_ENTRIES) {
        // Drop the least-recently-touched entries.
        entries.values.sortedByDescending { it.lastDecisionAtMs }
            .take(APPROVAL_STATS_MAX_ENTRIES)
            .associateBy { it.tool }
    } else {
        entries
    }
    return state.copy(entries = bounded)
}

/**
 * Pure: tools worth offering an "Always allow" shortcut for. A tool qualifies when the
 * user has approved it at least [threshold] times (once + per-chat), never denied it,
 * it is not already granted, it is eligible for Always-Allow at all (NO_ALWAYS_ALLOW
 * members can never be suggested), it is not a per-workspace tool, and it is not inside
 * a dismissal snooze. Sorted by approval count, capped at [cap].
 */
internal fun suggestionsFor(
    state: ApprovalStatsState,
    granted: Set<String>,
    nowMs: Long,
    threshold: Int = APPROVAL_SUGGESTION_THRESHOLD,
    cap: Int = APPROVAL_SUGGESTION_CAP,
): List<ApprovalStatEntry> =
    state.entries.values
        .filter { it.approvedOnce + it.approvedChat >= threshold }
        .filter { it.denied == 0 }
        .filter { it.tool !in granted }
        .filter { ToolApprovalDefaults.requiresApproval(it.tool) }
        .filter { ToolApprovalDefaults.allowsAlwaysAllow(it.tool) }
        .filter { !isWorkspaceToolName(it.tool) }
        .filter { it.dismissedAtMs == null || nowMs - it.dismissedAtMs >= APPROVAL_SUGGESTION_SNOOZE_MS }
        .sortedByDescending { it.approvedOnce + it.approvedChat }
        .take(cap)

/** Pure: stamp "Not now" on a tool's suggestion. */
internal fun dismissSuggestion(state: ApprovalStatsState, tool: String, nowMs: Long): ApprovalStatsState {
    val entry = state.entries[tool] ?: return state
    return state.copy(entries = state.entries + (tool to entry.copy(dismissedAtMs = nowMs)))
}

/** Pure: drop a tool's entry entirely (used once the grant lands — nothing left to count). */
internal fun clearTool(state: ApprovalStatsState, tool: String): ApprovalStatsState =
    state.copy(entries = state.entries - tool)

/**
 * Persistent per-tool approval tallies, backing the learned suggestions on
 * Settings → Tool approvals. Recorded at the single decision choke point
 * (ChatService.handleToolApproval) so every surface — in-app, Telegram, web — counts.
 *
 * Advisory only: suggestions never auto-grant. Applying one writes the existing
 * always-allow set (revocable there); dismissing snoozes for 30 days. The store holds
 * tool names, counts and timestamps — no conversation content — and is backed up with
 * the non-secret preference tier.
 */
class ToolApprovalStatsStore(private val context: Context) {
    private val store = context.toolApprovalStatsDataStore
    private val K_STATE = stringPreferencesKey("stats_json")

    val stateFlow: Flow<ApprovalStatsState> = store.data.map { decode(it[K_STATE]) }

    suspend fun current(): ApprovalStatsState = stateFlow.first()

    suspend fun record(tool: String, approved: Boolean, scope: String?) {
        val nowMs = System.currentTimeMillis()
        store.edit { prefs ->
            val state = decode(prefs[K_STATE])
            prefs[K_STATE] = encode(recordDecision(state, tool, approved, scope, nowMs))
        }
    }

    suspend fun dismiss(tool: String) {
        val nowMs = System.currentTimeMillis()
        store.edit { prefs ->
            prefs[K_STATE] = encode(dismissSuggestion(decode(prefs[K_STATE]), tool, nowMs))
        }
    }

    suspend fun clear(tool: String) {
        store.edit { prefs ->
            prefs[K_STATE] = encode(clearTool(decode(prefs[K_STATE]), tool))
        }
    }

    private fun decode(raw: String?): ApprovalStatsState =
        if (raw.isNullOrBlank()) {
            ApprovalStatsState()
        } else {
            runCatching { JsonInstant.decodeFromString(ApprovalStatsState.serializer(), raw) }
                .getOrDefault(ApprovalStatsState())
        }

    private fun encode(state: ApprovalStatsState): String =
        JsonInstant.encodeToString(ApprovalStatsState.serializer(), state)
}
