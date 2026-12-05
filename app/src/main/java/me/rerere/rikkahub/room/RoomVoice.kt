package me.rerere.rikkahub.room

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.loadedSettings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

/** What one draft call gives: a voice card and a role, each null when the answer had no usable one. */
data class RoomPersona(val voice: String? = null, val role: String? = null) {

    /** [current] with this draft in the fields that are still blank: his own text always wins. */
    fun fill(current: Assistant): Assistant = current.copy(
        roomVoice = current.roomVoice.ifBlank { voice?.let(RoomVoiceCard::clean).orEmpty() },
        roomRole = current.roomRole.ifBlank { role.orEmpty() },
    )

    companion object {
        /** Whether [assistant] lacks a voice card or a role (what a room drafts for it). */
        fun missing(assistant: Assistant): Boolean = assistant.roomVoice.isBlank() || assistant.roomRole.isBlank()
    }
}

/**
 * A member's voice card: one line on how it talks in a room ("blunt numbers guy, sceptical,
 * short"). It ends each of the member's turns ([RoomPreamble.cue]), so the agents sound like
 * themselves instead of one shared style. A member with no role gets one drafted in the same call.
 */
object RoomVoiceCard {

    /** The longest card a turn carries. */
    const val MAX_CHARS = 80

    /** The longest drafted role: a few words, one line under the name. */
    const val ROLE_MAX_CHARS = 60

    private const val SOURCE_MAX = 3_000
    private val WHITESPACE = Regex("\\s+")
    /** A label at the start of a line, bold or underlined or not: "Voice:", "**Voice**:", "__Role__:". */
    private val LABEL = Regex("^[*_\\s]*(\\w[\\w ]*?)[*_]*\\s*:")
    private val VOICE_LABELS = setOf("voice card", "voice", "card", "style", "tone")
    private val ROLE_LABELS = setOf("role", "role in the room", "role in room", "role in rooms", "role in the rooms")
    private val REFUSALS = listOf("i can't", "i cannot", "i can not", "sorry", "as an ai")

    /**
     * The one prompt that drafts a card from the agent's own instructions; for an agent with no
     * role, its role too (two labelled lines).
     */
    fun prompt(name: String, systemPrompt: String, role: String = ""): String = buildString {
        append("Write a voice card for an AI agent in a group chat: one line, at most ")
        append(MAX_CHARS).append(" characters, on how it talks. ")
        append("Three or four short descriptors, comma-separated, like \"blunt numbers guy, sceptical, short\" ")
        append("or \"warm planner, concrete, asks one question\". ")
        append("Base it on the agent's instructions below. No name, no quotes, no emoji, not a full sentence.\n")
        if (role.isBlank()) {
            append("Also write its role in the room: what it is good at, a few words, at most ")
            append(ROLE_MAX_CHARS).append(" characters, like \"travel and bookings\" or \"money and budgets\".\n")
            append("Write the card and the role in the language of the agent's instructions (English if there are none); ")
            append("keep the labels Voice: and Role: as they are.\n")
        } else {
            append("Write the card in the language of the agent's instructions (English if there are none).\n")
        }
        append('\n')
        append("Agent: ").append(name.trim().ifBlank { "unnamed" }).append('\n')
        if (role.isNotBlank()) append("Role: ").append(role.trim()).append('\n')
        append("Instructions:\n")
        append(systemPrompt.trim().take(SOURCE_MAX).ifBlank { "(none: a general assistant)" })
        append(if (role.isBlank()) "\n\nAnswer with two lines:\nVoice: <the card>\nRole: <the role>" else "\n\nAnswer with the line only.")
    }

    /** The card in the model's answer, or null when the answer is not a usable card. */
    fun parse(raw: String, name: String = ""): String? {
        var line = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("```") }
            ?: return null
        line = line.trimStart('-', '•', '>', ' ').trim()
        labelled(line)?.takeIf { (label, _) -> label in VOICE_LABELS }?.let { (_, rest) -> line = rest.trim() }
        val self = name.trim()
        if (self.isNotEmpty() && line.lowercase().startsWith(self.lowercase() + ":")) {
            line = line.substring(self.length + 1).trim()
        }
        line = unwrap(line)
        if (!usable(line)) return null
        return clean(line).ifBlank { null }
    }

    /**
     * The card and the role in a draft's answer: a "Role:" line is the role, the first other line
     * the card, in either order. Whatever is not usable is null.
     */
    fun parseDraft(raw: String, name: String = ""): RoomPersona {
        var voice: String? = null
        var role: String? = null
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("```") }
            .forEach { line ->
                val tagged = labelled(line.trimStart('-', '•', '>', ' '))
                when {
                    tagged != null && tagged.first in ROLE_LABELS -> if (role == null) {
                        role = unwrap(tagged.second).takeIf(::usable)?.let { clean(it, ROLE_MAX_CHARS) }?.ifBlank { null }
                    }
                    voice == null -> voice = parse(line, name)
                }
            }
        return RoomPersona(voice, role)
    }

    /** What a card (or, with [max], a role) may be: one line, cut at a comma or a space when too long. */
    fun clean(input: String, max: Int = MAX_CHARS): String {
        val line = input.replace(WHITESPACE, " ").trim()
        if (line.length <= max) return line
        val head = line.take(max)
        // A whole descriptor reads better than half of one: a comma in the second half wins.
        val comma = head.lastIndexOf(',')
        val cut = if (comma >= max / 2) comma else head.lastIndexOf(' ')
        return (if (cut >= MIN_CHARS) head.take(cut) else head).trimEnd(',', ' ', '.')
    }

    /** The label a line starts with (lower case, without its bold or underline) and the text after it. */
    private fun labelled(line: String): Pair<String, String>? {
        val match = LABEL.find(line) ?: return null
        return match.groupValues[1].trim().lowercase() to line.substring(match.range.last + 1)
    }

    private fun unwrap(text: String): String =
        text.trim('"', '\'', '“', '”', '«', '»', '*', '_', '`', ' ').trimEnd('.', ' ')

    private fun usable(line: String): Boolean {
        if (line.length < MIN_CHARS) return false
        val lower = line.lowercase()
        return REFUSALS.none { lower.startsWith(it) }
    }

    private const val MIN_CHARS = 3
}

private const val TAG = "RoomVoice"

/**
 * The draft's limits: a card and a role are two short lines; a model that always thinks needs
 * room for its thinking, which counts against the same limit.
 */
private val DRAFT_LIMITS = RoomQuickLimits(
    fastTimeoutMs = 15_000L,
    ownTimeoutMs = 20_000L,
    tokens = 120,
    thinkingTimeoutMs = 30_000L,
    thinkingTokens = 3_000,
)

/** The model a draft runs on: the fast model when set and on, else the member's own ([roomQuickModel]). */
internal fun roomDraftModel(settings: Settings, assistant: Assistant): RoomQuickModel? =
    roomQuickModel(settings, assistant.chatModelId ?: settings.chatModelId, DRAFT_LIMITS)

/**
 * One call drafts [assistant]'s voice card from its own system prompt (the Draft button in Room →
 * Members); a blank role is filled from the same answer. Null when no model can run, the call
 * fails or times out, or the answer is not a usable card (the caller keeps whatever card it had).
 */
suspend fun draftRoomVoice(assistant: Assistant): String? {
    val deps = draftDeps() ?: return null
    val model = roomDraftModel(loadedSettings(deps.settingsStore.settingsFlow), assistant) ?: return null
    return draftVoiceFillingRole(assistant, deps.providerManager.asker(model)) { fill ->
        deps.settingsStore.update { stored ->
            stored.copy(assistants = stored.assistants.map { if (it.id == assistant.id) fill(it) else it })
        }
    }
}

/**
 * [draftRoomVoice] with the call and the write supplied: the card goes back to the editor (which
 * saves it); a role in the answer is written at once, only where the stored role is still blank.
 */
internal suspend fun draftVoiceFillingRole(
    assistant: Assistant,
    ask: suspend (String) -> String?,
    write: suspend ((Assistant) -> Assistant) -> Unit,
): String? {
    val drafted = draftRoomPersona(assistant, ask) ?: return null
    drafted.role?.let { role -> write { current -> RoomPersona(role = role).fill(current) } }
    return drafted.voice
}

/**
 * When a room is made or a member joins: each member's missing voice card and role are drafted in
 * the background, one call per member, on [scope] (the app's, so leaving the screen does not cut
 * it). A failed draft leaves the fields blank, silently; the Draft button still works.
 */
fun draftMissingRoomPersonas(scope: CoroutineScope, members: List<Uuid>) {
    members.distinct().forEach { member -> scope.launch(Dispatchers.IO) { draftMissingRoomPersona(member) } }
}

private suspend fun draftMissingRoomPersona(member: Uuid) {
    val deps = draftDeps() ?: return
    val settings = loadedSettings(deps.settingsStore.settingsFlow)
    val assistant = settings.getAssistantById(member) ?: return
    if (!RoomPersona.missing(assistant)) return
    val model = roomDraftModel(settings, assistant) ?: return
    fillMissingPersona(assistant, deps.providerManager.asker(model)) { fill ->
        deps.settingsStore.update { stored ->
            stored.copy(assistants = stored.assistants.map { if (it.id == member) fill(it) else it })
        }
    }
}

/**
 * One call drafts what [assistant] lacks, and [write] puts the answer only into the fields that
 * are still blank when it arrives ([RoomPersona.fill] runs on the stored agent), so an edit he
 * made while the call ran wins. Nothing missing: no call. No usable answer: nothing written.
 */
internal suspend fun fillMissingPersona(
    assistant: Assistant,
    ask: suspend (String) -> String?,
    write: suspend ((Assistant) -> Assistant) -> Unit,
) {
    if (!RoomPersona.missing(assistant)) return
    val drafted = draftRoomPersona(assistant, ask) ?: return
    if (drafted.voice == null && drafted.role == null) return
    write { current -> drafted.fill(current) }
}

/** The draft call with the model supplied: the prompt goes in, the raw answer comes out. */
internal suspend fun draftRoomPersona(assistant: Assistant, ask: suspend (String) -> String?): RoomPersona? {
    val prompt = RoomVoiceCard.prompt(assistant.name, assistant.systemPrompt, assistant.roomRole)
    val raw = try {
        ask(prompt)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failed: Exception) {
        Log.w(TAG, "voice card draft failed", failed)
        null
    } ?: return null
    return RoomVoiceCard.parseDraft(raw, assistant.name)
}

private class DraftDeps(val settingsStore: SettingsStore, val providerManager: ProviderManager)

private fun draftDeps(): DraftDeps? {
    val koin = GlobalContext.getOrNull() ?: return null
    return DraftDeps(koin.getOrNull<SettingsStore>() ?: return null, koin.getOrNull<ProviderManager>() ?: return null)
}

private fun ProviderManager.asker(quick: RoomQuickModel): suspend (String) -> String? = { prompt ->
    withTimeoutOrNull(quick.timeoutMs) {
        getProviderByType(quick.provider).generateBackgroundText(
            source = "room_voice",
            providerSetting = quick.provider,
            messages = listOf(UIMessage.user(prompt)),
            params = backgroundTextGenerationParams(quick.model, quick.reasoning).copy(maxTokens = quick.maxTokens),
        ).message.toText()
    }
}
