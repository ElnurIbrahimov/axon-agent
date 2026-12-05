package me.rerere.rikkahub.data.companion

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.utils.JsonInstant

private val Context.companionDataStore by preferencesDataStore(name = "companion")
private val COMPANION_STATE_KEY = stringPreferencesKey("companion_state_json")

private const val DAY_MS = 24L * 60 * 60 * 1000

/**
 * F11 Companionship — one record per assistant, persisted in its own DataStore file so the
 * giant settings store stays untouched. Feeds the "## Continuity" prompt block: days known,
 * exchanged turns, conversation count, and earned milestones.
 */
@Serializable
data class CompanionRecord(
    val firstChatAtMs: Long,
    val turns: Long = 0,
    /** Distinct conversation ids seen (capped) — powers the conversation count. */
    val conversationIds: List<String> = emptyList(),
    /** Milestone name -> the time it was earned (never rewritten once set). */
    val milestones: Map<String, Long> = emptyMap(),
) {
    val conversations: Int get() = conversationIds.size
}

@Serializable
data class CompanionState(
    val perAssistant: Map<String, CompanionRecord> = emptyMap(),
)

/** Milestone thresholds — turn counts and relationship ages in days. */
internal object CompanionMilestones {
    const val TURNS_100 = "turns_100"
    const val TURNS_1000 = "turns_1000"
    const val DAYS_30 = "days_30"
    const val DAYS_100 = "days_100"
    const val DAYS_365 = "days_365"

    fun reached(turns: Long, days: Long): List<String> = buildList {
        if (turns >= 100) add(TURNS_100)
        if (turns >= 1000) add(TURNS_1000)
        if (days >= 30) add(DAYS_30)
        if (days >= 100) add(DAYS_100)
        if (days >= 365) add(DAYS_365)
    }
}

internal const val MAX_TRACKED_CONVERSATIONS = 100

/** Pure: apply one recorded interactive turn to [record] at [nowMs]. */
internal fun applyTurn(record: CompanionRecord, conversationId: String, nowMs: Long): CompanionRecord {
    val turns = record.turns + 1
    val ids = if (conversationId in record.conversationIds ||
        record.conversationIds.size >= MAX_TRACKED_CONVERSATIONS
    ) {
        record.conversationIds
    } else {
        record.conversationIds + conversationId
    }
    val days = ((nowMs - record.firstChatAtMs) / DAY_MS).coerceAtLeast(0)
    val milestones = record.milestones.toMutableMap()
    CompanionMilestones.reached(turns, days).forEach { milestone ->
        if (milestone !in milestones) milestones[milestone] = nowMs
    }
    return record.copy(turns = turns, conversationIds = ids, milestones = milestones)
}

/**
 * Pure: the model-facing "## Continuity" block, or null when nothing has been recorded yet
 * (a brand-new assistant must NOT be told it knows the user). Deliberately honest about the
 * counts only — the "never fabricate shared history" line keeps the block from turning into
 * license to confabulate.
 */
internal fun companionSnippet(record: CompanionRecord?, nowMs: Long): String? {
    if (record == null || record.turns <= 0) return null
    val days = ((nowMs - record.firstChatAtMs) / DAY_MS).coerceAtLeast(0)
    val dayLabel = when {
        days >= 365 -> "${days / 365}y"
        days >= 30 -> "${days / 30}mo"
        else -> "${days}d"
    }
    val milestoneLabel = record.milestones.keys.sorted().joinToString(", ") { milestone ->
        when (milestone) {
            // Full-protocol round - `turns` counts assistant turns, not messages; the
            // prompt snippet told the model "messages" (roughly 2x the real figure).
            CompanionMilestones.TURNS_100 -> "100 turns exchanged"
            CompanionMilestones.TURNS_1000 -> "1000 turns exchanged"
            CompanionMilestones.DAYS_30 -> "1 month together"
            CompanionMilestones.DAYS_100 -> "100 days together"
            CompanionMilestones.DAYS_365 -> "1 year together"
            else -> milestone
        }
    }
    return buildString {
        appendLine("## Continuity")
        appendLine(
            "You have been talking with this user for $dayLabel; " +
                "${record.turns} turns across ${record.conversations} conversation(s).",
        )
        if (milestoneLabel.isNotBlank()) {
            appendLine("Milestones so far: $milestoneLabel.")
        }
        append("Speak with earned, natural familiarity. Reference shared history only when it is ")
        append("supported by memory or the current conversation — never fabricate shared experiences.")
    }
}

class CompanionPreferences(
    context: Context,
    /** The app's companion file; a test hands in one in memory (that file is one per process). */
    private val store: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> = context.companionDataStore,
) {

    fun stateFlow(): Flow<CompanionState> = store.data.map { prefs ->
        decodeState(prefs[COMPANION_STATE_KEY])
    }

    suspend fun snapshot(): CompanionState = stateFlow().first()

    /** Record one interactive assistant turn for [assistantId]; returns the updated record. */
    suspend fun recordTurn(
        assistantId: String,
        conversationId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): CompanionRecord {
        var updated: CompanionRecord? = null
        store.edit { prefs ->
            val state = decodeState(prefs[COMPANION_STATE_KEY])
            val existing = state.perAssistant[assistantId] ?: CompanionRecord(firstChatAtMs = nowMs)
            val next = applyTurn(existing, conversationId, nowMs)
            updated = next
            prefs[COMPANION_STATE_KEY] = JsonInstant.encodeToString(
                CompanionState.serializer(),
                state.copy(perAssistant = state.perAssistant + (assistantId to next)),
            )
        }
        return updated ?: error("companion recordTurn finished without a record")
    }

    /** The continuity block for one assistant, or null when nothing is recorded yet. */
    suspend fun snippetFor(assistantId: String, nowMs: Long = System.currentTimeMillis()): String? =
        companionSnippet(snapshot().perAssistant[assistantId], nowMs)

    suspend fun record(assistantId: String): CompanionRecord? = snapshot().perAssistant[assistantId]

    fun recordFlow(assistantId: String): Flow<CompanionRecord?> =
        stateFlow().map { it.perAssistant[assistantId] }

    suspend fun clear(assistantId: String) {
        store.edit { prefs ->
            val state = decodeState(prefs[COMPANION_STATE_KEY])
            prefs[COMPANION_STATE_KEY] = JsonInstant.encodeToString(
                CompanionState.serializer(),
                state.copy(perAssistant = state.perAssistant - assistantId),
            )
        }
    }

    private fun decodeState(json: String?): CompanionState =
        json?.let {
            runCatching { JsonInstant.decodeFromString(CompanionState.serializer(), it) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        } ?: CompanionState()
}
