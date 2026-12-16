package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

private const val TAG = "QueuedInputStore"

private val Context.queuedInputDataStore by preferencesDataStore(name = "queued_input")
private val QUEUED_INPUT_STATE_KEY = stringPreferencesKey("queued_input_state_json")

/** Where an unreadable kept state is set aside (one slot, the newest wins). */
private val QUEUED_INPUT_UNREADABLE_KEY = stringPreferencesKey("queued_input_state_unreadable")

/** One save per burst of queue changes. */
internal const val QUEUED_INPUT_SAVE_DEBOUNCE_MS = 250L

/** Chats whose queued input is kept; the oldest by [PersistedChatInput.savedAtMs] go first. */
internal const val MAX_QUEUED_INPUT_CHATS = 50

/** One queued message as stored: its parts as JSON (attachments name files in upload/). */
@Serializable
data class PersistedQueuedMessage(
    val parts: List<String>,
    val answer: Boolean = true,
    val researchDepth: String? = null,
    val replyTo: String? = null,
    val replyToMessage: String? = null,
    val whisper: Boolean = false,
    val hearOut: Boolean = false,
    /** Sent from the web companion ([QueuedMessage.webTurn]): still the browser's when Resume sends it. */
    val webTurn: Boolean = false,
)

/** What one chat had waiting: queued messages and mid-task steer notes. */
@Serializable
data class PersistedChatInput(
    val messages: List<PersistedQueuedMessage> = emptyList(),
    val steerNotes: List<String> = emptyList(),
    val savedAtMs: Long = 0L,
    /** A steer note came from the web companion: the message they come back as is the browser's. */
    val steerFromWeb: Boolean = false,
) {
    val isEmpty: Boolean get() = messages.isEmpty() && steerNotes.isEmpty()
}

@Serializable
data class QueuedInputState(val chats: Map<String, PersistedChatInput> = emptyMap())

/** Pure: store or replace one chat's input; null or empty removes the entry. */
internal fun upsertInput(state: QueuedInputState, conversationId: String, input: PersistedChatInput?): QueuedInputState =
    if (input == null || input.isEmpty) {
        state.copy(chats = state.chats - conversationId)
    } else {
        state.copy(chats = state.chats + (conversationId to input))
    }

/** Pure: keep only the [max] most recently saved chats. */
internal fun pruneInputs(state: QueuedInputState, max: Int = MAX_QUEUED_INPUT_CHATS): QueuedInputState {
    if (state.chats.size <= max) return state
    val keep = state.chats.entries.sortedByDescending { it.value.savedAtMs }.take(max).associate { it.key to it.value }
    return state.copy(chats = keep)
}

/**
 * What of a chat's queue and steer notes is worth keeping across process death, or null when
 * nothing is. A message the app itself wrote to drive a run ([QueuedMessage.appOrigin]) belongs
 * to that run, a voice message's waiter ([QueuedMessage.reply]) dies with the process, and a
 * sub-agent's report (its [UIMessagePart.SubAgentResult] parts; it carries no appOrigin, which
 * would hide its chip in the chat) is not something he typed, so none of them is kept. Nor is a
 * message someone else wrote ([QueuedMessage.notPresent]): kept, it would come back on his Resume
 * as if it were his.
 */
internal fun persistableInput(
    queue: List<QueuedMessage>,
    steer: List<String>,
    nowMs: Long,
    steerFromWeb: Boolean = false,
): PersistedChatInput? {
    val messages = queue
        .filter { m -> m.appOrigin == null && !m.notPresent && m.reply == null && m.parts.none { it is UIMessagePart.SubAgentResult } }
        .map { m ->
            PersistedQueuedMessage(
                parts = m.parts.map { JsonInstant.encodeToString(UIMessagePart.serializer(), it) },
                answer = m.answer,
                researchDepth = m.researchDepth,
                replyTo = m.replyTo?.toString(),
                replyToMessage = m.replyToMessage?.toString(),
                whisper = m.whisper,
                hearOut = m.hearOut,
                webTurn = m.webTurn,
            )
        }
    val notes = steer.filter { it.isNotBlank() }
    return PersistedChatInput(messages, notes, nowMs, steerFromWeb = steerFromWeb && notes.isNotEmpty())
        .takeUnless { it.isEmpty }
}

/** What comes back of a chat's kept input, and how many messages could not be read back. */
internal data class RestoredInput(val messages: List<QueuedMessage>, val unreadable: Int)

/**
 * The kept input as messages to queue again, each marked [QueuedMessage.restored] (only his Resume
 * sends them): each stored message, then the steer notes joined into one message, since the turn
 * they were meant for is gone. A message with a part that no longer decodes is left out whole
 * and counted in [RestoredInput.unreadable] (he is told), so it never goes out without its
 * attachment.
 */
internal fun restoredInput(input: PersistedChatInput): RestoredInput {
    var unreadable = 0
    val messages = input.messages.mapNotNull { m ->
        val decoded = m.parts.map { raw ->
            runCatching { JsonInstant.decodeFromString(UIMessagePart.serializer(), raw) }
                .onFailure { e -> runCatching { Log.w(TAG, "a queued part no longer decodes", e) } }
                .getOrNull()
        }
        if (decoded.any { it == null }) {
            unreadable++
            return@mapNotNull null
        }
        decoded.filterNotNull().takeIf { it.isNotEmpty() }?.let {
            QueuedMessage(
                parts = it,
                answer = m.answer,
                researchDepth = m.researchDepth,
                replyTo = m.replyTo?.let(::uuidOrNull),
                replyToMessage = m.replyToMessage?.let(::uuidOrNull),
                whisper = m.whisper,
                hearOut = m.hearOut,
                restored = true,
                webTurn = m.webTurn,
            )
        }
    }
    val notes = input.steerNotes.filter { it.isNotBlank() }
    val steer = notes.takeIf { it.isNotEmpty() }
        ?.let { QueuedMessage(parts = listOf(UIMessagePart.Text(it.joinToString("\n\n"))), restored = true, webTurn = input.steerFromWeb) }
    return RestoredInput(messages + listOfNotNull(steer), unreadable)
}

/** Every kept message part as stored (Files → Clean keeps the files they name). */
internal fun allInputParts(state: QueuedInputState): List<String> =
    state.chats.values.flatMap { chat -> chat.messages.flatMap { it.parts } }

private fun uuidOrNull(raw: String): Uuid? = try {
    Uuid.parse(raw)
} catch (e: IllegalArgumentException) {
    runCatching { Log.w(TAG, "a kept room id is not a uuid: $raw", e) }
    null
}

/**
 * Queued messages and steer notes per chat, kept across process death and app updates in their
 * own DataStore file (no schema change). Modelled on the chat draft store.
 */
class QueuedInputStore(
    private val context: Context,
    /** The chat-engine test rig passes an in-memory store. */
    dataStore: DataStore<Preferences>? = null,
) {

    private val store by lazy { dataStore ?: context.queuedInputDataStore }

    private val movedAside = java.util.concurrent.atomic.AtomicBoolean(false)

    /** True once after an edit set an unreadable kept state aside, so he is told once. */
    fun consumeMovedAside(): Boolean = movedAside.getAndSet(false)

    /** Replace [conversationId]'s kept input; [input] is read inside the edit, so the newest wins. */
    suspend fun put(conversationId: String, input: () -> PersistedChatInput?) {
        var setAside: IllegalArgumentException? = null
        store.edit { prefs ->
            val next = pruneInputs(upsertInput(stateForEdit(prefs) { setAside = it }, conversationId, input()))
            prefs[QUEUED_INPUT_STATE_KEY] = JsonInstant.encodeToString(QueuedInputState.serializer(), next)
        }
        setAside?.let(::noteSetAside)
    }

    suspend fun put(conversationId: String, input: PersistedChatInput?) = put(conversationId) { input }

    /** Read and remove [conversationId]'s kept input in one edit, so it is restored once. */
    suspend fun take(conversationId: String): PersistedChatInput? {
        var taken: PersistedChatInput? = null
        var setAside: IllegalArgumentException? = null
        store.edit { prefs ->
            val state = stateForEdit(prefs) { setAside = it }
            taken = state.chats[conversationId] ?: return@edit
            prefs[QUEUED_INPUT_STATE_KEY] =
                JsonInstant.encodeToString(QueuedInputState.serializer(), state.copy(chats = state.chats - conversationId))
        }
        setAside?.let(::noteSetAside)
        return taken
    }

    /**
     * Every kept message part as stored (Files → Clean keeps the files they name). An unreadable
     * state, and the one set aside, are handed over as raw text, so the files they name are kept.
     */
    suspend fun allParts(): List<String> {
        val prefs = store.data.first()
        val kept = prefs[QUEUED_INPUT_STATE_KEY]?.let { raw ->
            runCatching { JsonInstant.decodeFromString(QueuedInputState.serializer(), raw) }
                .onFailure { e -> runCatching { Log.w(TAG, "kept queued input unreadable; Clean keeps what it names", e) } }
                .getOrNull()
                ?.let(::allInputParts)
                ?: listOf(raw)
        }.orEmpty()
        return kept + listOfNotNull(prefs[QUEUED_INPUT_UNREADABLE_KEY])
    }

    /**
     * The kept state an edit starts from. An unreadable one is set aside under
     * [QUEUED_INPUT_UNREADABLE_KEY] in this same edit and the edit starts fresh: starting empty
     * over it wiped every chat's kept queue, and refusing to write turned saving off for good.
     * [onSetAside] hears of it inside the edit; the caller acts on it only once the edit landed.
     */
    private fun stateForEdit(prefs: MutablePreferences, onSetAside: (IllegalArgumentException) -> Unit): QueuedInputState {
        val raw = prefs[QUEUED_INPUT_STATE_KEY] ?: return QueuedInputState()
        return try {
            JsonInstant.decodeFromString(QueuedInputState.serializer(), raw)
        } catch (e: IllegalArgumentException) {
            prefs[QUEUED_INPUT_UNREADABLE_KEY] = raw
            prefs.remove(QUEUED_INPUT_STATE_KEY)
            onSetAside(e)
            QueuedInputState()
        }
    }

    /** The set-aside landed with its edit: logged once, and he is told once. A failed write does neither. */
    private fun noteSetAside(e: IllegalArgumentException) {
        runCatching { Log.w(TAG, "kept queued input unreadable; set aside, starting fresh", e) }
        movedAside.set(true)
    }
}
