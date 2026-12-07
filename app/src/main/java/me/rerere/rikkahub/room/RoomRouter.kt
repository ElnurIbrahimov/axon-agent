package me.rerere.rikkahub.room

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.Uuid

/** What the router's call came to: whom his message is for, or "everyone may answer" when it decided nothing. */
data class RoomRouting(
    val addressing: RoomAddressing,
    /** The call decided nothing (a timeout, a failure, an unreadable answer): everyone may answer. */
    val fellBack: Boolean = false,
    /** What broke the call, for the log; null on a timeout or an unreadable answer. */
    val failure: Throwable? = null,
)

/**
 * Whom an owner message in a room is for when he did not say it outright. One short JSON call on
 * the room's quick model ([LIMITS]) reads his message and the last few lines before it, and says
 * which members he is talking to (named anywhere in the message, spelled loosely, or the one he
 * is plainly still talking with), whether he wants every member to answer, and whether it is a
 * hello or goodbye to the group.
 *
 * Hard rules never reach it ([decides]): a whisper, a swipe reply, an @name or @everyone,
 * "Hear X out", "Decide:", today's budget used up, and a plain "thanks" or "ok". A reply or an
 * @name goes only to the member it names; the others stay out.
 *
 * When the call fails, cannot run, or takes longer than [TIMEOUT_MS], everyone may answer
 * ([EVERYONE_MAY_ANSWER]): the host answers first, and each other member, in its own turn, still
 * decides whether it has something to say ([RoomInTurn.plan]).
 */
object RoomRouter {

    /** The call's time limit: past it the room goes on as if nobody in particular was meant. */
    const val TIMEOUT_MS = 4_000L

    /** Its answer is one small JSON object. */
    private const val TOKENS = 160

    /** A member's own model that always thinks gets room for a little thinking before the answer. */
    private const val THINKING_TOKENS = 1_500

    /** The same limits on the fast model and on a member's own: the room waits no longer either way. */
    val LIMITS = RoomQuickLimits(
        fastTimeoutMs = TIMEOUT_MS,
        ownTimeoutMs = TIMEOUT_MS,
        tokens = TOKENS,
        thinkingTimeoutMs = TIMEOUT_MS,
        thinkingTokens = THINKING_TOKENS,
    )

    /** Nobody in particular: everyone may answer, and each may stay quiet. */
    val EVERYONE_MAY_ANSWER = RoomAddressing()

    /** How the call's prompt opens. */
    const val PROMPT_HEAD = "You decide whom a new message in a group chat is for."

    private const val MESSAGE_MAX = 1_200
    private const val RECENT_MAX = 300
    private const val ROLE_MAX = 120

    private val KEYS = setOf("to", "everyone", "greeting")

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** A member as the call sees it. */
    data class Member(val name: String, val role: String = "", val voice: RoomVoice = RoomVoice.NORMAL)

    /**
     * Whether a hard rule already decides who answers [input]: a whisper, a swipe reply, "Hear X
     * out", today's budget used up, an @name or @everyone, or a "Decide:" vote.
     */
    fun hardRule(input: WaveInput): Boolean =
        input.whisperTo != null || input.hearOut != null || input.replyTo != null || input.capReached ||
            RoomMention.mentions(input.text, input.members, input.names).any { it.everyone || it.member != null } ||
            RoomDecide.isQuestion(input.text)

    /**
     * Whether the call reads whom [input] is for: words in a room of two or more, no hard rule, and
     * not a plain acknowledgement ("thanks", "ok"), which nobody needs to answer.
     */
    fun decides(input: WaveInput): Boolean =
        input.text.isNotBlank() && input.members.size > 1 && !hardRule(input) && !RoomInTurn.ackOnly(input)

    /**
     * Whom [input] is for, or null when a hard rule decides it and nothing is called ([decides]).
     * [ask] sends the prompt to the room's quick model and returns its answer (null: it gave
     * none). [recent]: the last few lines before his message, oldest first (speaker name, text).
     */
    suspend fun route(
        input: WaveInput,
        recent: List<Pair<String, String>> = emptyList(),
        roles: Map<Uuid, String> = emptyMap(),
        timeoutMs: Long = TIMEOUT_MS,
        ask: suspend (prompt: String) -> String?,
    ): RoomRouting? {
        if (!decides(input)) return null
        val prompt = prompt(
            ownerName = input.ownerName,
            message = input.text,
            members = input.members.map { Member(input.names[it].orEmpty(), roles[it].orEmpty(), input.voiceOf(it)) },
            recent = recent,
            attachment = input.hasAttachments,
        )
        val raw = try {
            withTimeoutOrNull(timeoutMs) { ask(prompt) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return RoomRouting(EVERYONE_MAY_ANSWER, fellBack = true, failure = failure)
        }
        val read = raw?.let { parse(it, input.members, input.names) }
            ?: return RoomRouting(EVERYONE_MAY_ANSWER, fellBack = true)
        return RoomRouting(read)
    }

    fun prompt(
        ownerName: String,
        message: String,
        members: List<Member>,
        /** The last few lines before [message], oldest first: speaker name and text. */
        recent: List<Pair<String, String>> = emptyList(),
        /** His message carries a picture or a file. */
        attachment: Boolean = false,
    ): String = buildString {
        val owner = RoomOwnerName.label(ownerName)
        append(PROMPT_HEAD).append(' ')
        append("The chat is between $owner and the members below, who are AI characters. ")
        append("Read $owner's new message together with what was said just before it.\n\n")
        append("Members:\n")
        members.filter { it.name.isNotBlank() }.forEach { member ->
            append("- ").append(member.name.trim())
            if (member.role.isNotBlank()) append(": ").append(member.role.trim().replace('\n', ' ').take(ROLE_MAX))
            if (member.voice == RoomVoice.NAMED_ONLY) append(" (speaks only when named)")
            append('\n')
        }
        if (recent.isNotEmpty()) {
            append("\nJust before it:\n")
            recent.forEach { (who, text) ->
                append(who.ifBlank { "Someone" }).append(": ").append(text.replace('\n', ' ').trim().take(RECENT_MAX)).append('\n')
            }
        }
        append("\nNew message from $owner")
        if (attachment) append(" (with an attachment)")
        append(":\n").append(message.trim().take(MESSAGE_MAX)).append("\n\n")
        append("Decide:\n")
        append("- \"to\": the members $owner is talking to: the ones he names or calls anywhere in the message, ")
        append("even misspelled, or the one he is plainly still talking with (he answers what she just said). ")
        append("Leave it empty when the message is for the group in general and anyone could answer.\n")
        append("- \"everyone\": true only when he wants every member to answer (he asks each of them, or calls on all of them).\n")
        append("- \"greeting\": true when the message is a hello or a goodbye to the group.\n")
        append("A member marked \"speaks only when named\" goes in \"to\" only when he names it.\n\n")
        append("Answer with JSON only: {\"to\": [\"Name\"], \"everyone\": false, \"greeting\": false}")
    }

    /**
     * Whom the call's answer [raw] says the message is for, or null when it cannot be read (no JSON
     * object, or none of "to", "everyone", "greeting"). Tolerant: code fences and text around the
     * JSON, a single name instead of a list, a name in any case or with "@", a member's first name
     * when no other member has it, or a member's id. Names that are not in the room are left out,
     * so "to" holds room members only, in the order given, each once.
     */
    fun parse(raw: String, members: List<Uuid>, names: Map<Uuid, String>): RoomAddressing? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val obj = try {
            json.parseToJsonElement(raw.substring(start, end + 1)) as? JsonObject
        } catch (unreadable: IllegalArgumentException) {
            null
        } ?: return null
        if (KEYS.none { it in obj }) return null
        val said = when (val to = obj["to"]) {
            is JsonArray -> to.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(to.contentOrNull)
            else -> emptyList()
        }
        return RoomAddressing(
            named = said.mapNotNull { member(it, members, names) }.distinct(),
            everyone = flag(obj["everyone"]),
            greeting = flag(obj["greeting"]),
        )
    }

    private fun flag(value: JsonElement?): Boolean =
        (value as? JsonPrimitive)?.contentOrNull?.trim()?.equals("true", ignoreCase = true) == true

    /** The room member [raw] names: its whole name, its id, or a first name no other member has. */
    private fun member(raw: String, members: List<Uuid>, names: Map<Uuid, String>): Uuid? {
        val key = raw.trim().removePrefix("@").trim().lowercase()
        if (key.isEmpty()) return null
        fun nameOf(id: Uuid) = names[id].orEmpty().trim().lowercase()
        members.firstOrNull { nameOf(it) == key }?.let { return it }
        members.firstOrNull { it.toString().equals(key, ignoreCase = true) }?.let { return it }
        return members.filter { id -> nameOf(id).substringBefore(' ').let { it.isNotEmpty() && it == key } }.singleOrNull()
    }
}
