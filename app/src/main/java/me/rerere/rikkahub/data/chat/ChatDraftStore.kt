package me.rerere.rikkahub.data.chat

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.utils.JsonInstant

private val Context.chatDraftsDataStore by preferencesDataStore(name = "chat_drafts")
private val DRAFTS_STATE_KEY = stringPreferencesKey("chat_drafts_state_json")

/** Debounce for the composer draft writer - one save per typing pause. */
internal const val DRAFT_SAVE_DEBOUNCE_MS = 700L

/** Cap for persisted drafts; the oldest by [DraftEntry.updatedAtMs] are pruned first. */
internal const val MAX_DRAFTS = 100

/**
 * One unsent composer draft. [updatedAtMs] feeds the oldest-first pruning; [parts] holds the
 * attachments (each part as JSON), so a screenshot added to a draft survives too.
 */
@Serializable
data class DraftEntry(val text: String, val updatedAtMs: Long, val parts: List<String> = emptyList())

/** The draft's attachments as stored. */
internal fun encodeDraftParts(parts: List<me.rerere.ai.ui.UIMessagePart>): List<String> =
    parts.filterNot { it is me.rerere.ai.ui.UIMessagePart.Text }
        .map { JsonInstant.encodeToString(me.rerere.ai.ui.UIMessagePart.serializer(), it) }

/** Stored attachments back as parts; one that no longer decodes is skipped. */
internal fun decodeDraftParts(parts: List<String>): List<me.rerere.ai.ui.UIMessagePart> =
    parts.mapNotNull { runCatching { JsonInstant.decodeFromString(me.rerere.ai.ui.UIMessagePart.serializer(), it) }.getOrNull() }

/** Persisted shape: per-conversation drafts. */
@Serializable
data class DraftsState(val drafts: Map<String, DraftEntry> = emptyMap())

/**
 * Pure: store/replace one draft. Blank text REMOVES the entry - the composer was cleared
 * (send, explicit clear, or the user wiped the text), so a stale draft must not linger.
 */
internal fun upsertDraft(
    state: DraftsState,
    conversationId: String,
    text: String,
    nowMs: Long,
    parts: List<String> = emptyList(),
): DraftsState = if (text.isBlank() && parts.isEmpty()) {
    state.copy(drafts = state.drafts - conversationId)
} else {
    state.copy(drafts = state.drafts + (conversationId to DraftEntry(text, nowMs, parts)))
}

/** Pure: keep only the [max] newest drafts by timestamp. */
internal fun pruneDrafts(state: DraftsState, max: Int = MAX_DRAFTS): DraftsState {
    if (state.drafts.size <= max) return state
    val keep = state.drafts.entries
        .sortedByDescending { it.value.updatedAtMs }
        .take(max)
        .associate { it.key to it.value }
    return state.copy(drafts = keep)
}

/**
 * Composer draft persistence - typed-but-unsent text survives process death and
 * conversation switching. Text only by design: attachments are heavy artefacts that may
 * already be cleaned up (and are re-pickable), and an edit-in-progress buffer is never
 * drafted because without its editing state it would resurface as a NEW message.
 * Own DataStore file so the settings store stays untouched.
 */
class ChatDraftStore(private val context: Context) {

    private val store = context.chatDraftsDataStore

    suspend fun get(conversationId: String): String? = readState().drafts[conversationId]?.text

    /** The whole draft: text and attachments. */
    suspend fun getDraft(conversationId: String): DraftEntry? = readState().drafts[conversationId]

    /** Every unsent draft's attachments as stored (Files → Clean keeps the files they name). */
    suspend fun allDraftParts(): List<String> = readState().drafts.values.flatMap { it.parts }

    suspend fun save(conversationId: String, text: String, parts: List<me.rerere.ai.ui.UIMessagePart> = emptyList()) {
        val nowMs = System.currentTimeMillis()
        store.edit { prefs ->
            val next = pruneDrafts(
                upsertDraft(decodeState(prefs[DRAFTS_STATE_KEY]), conversationId, text, nowMs, encodeDraftParts(parts)),
            )
            prefs[DRAFTS_STATE_KEY] = JsonInstant.encodeToString(DraftsState.serializer(), next)
        }
    }

    private suspend fun readState(): DraftsState = decodeState(store.data.first()[DRAFTS_STATE_KEY])

    private fun decodeState(raw: String?): DraftsState =
        raw?.let { runCatching { JsonInstant.decodeFromString(DraftsState.serializer(), it) }.getOrNull() }
            ?: DraftsState()
}
