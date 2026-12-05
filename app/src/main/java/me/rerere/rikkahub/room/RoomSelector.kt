package me.rerere.rikkahub.room

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.Uuid

/** What a member does once it has read the lead's answer ([RoomSelector.parseTakes]). */
sealed interface MemberTake {
    /**
     * An emoji, like a tapback: no model call. On the lead's answer, or with [toOwner] on the
     * owner's message it answers (a 👋 back to his "hey").
     */
    data class React(val emoji: String, val toOwner: Boolean = false) : MemberTake

    /** One line it would add: it gets a real turn with this as its intent. */
    data class Add(val line: String) : MemberTake

    /**
     * Where it disagrees with the lead, in one line: a real turn like an add (under the same cap),
     * and the lead may answer it once ([RoomLeadFirst.comeback]).
     */
    data class PushBack(val line: String) : MemberTake
}

/** The line of an add or a push back; null for an emoji. */
val MemberTake.line: String?
    get() = when (val take = this) {
        is MemberTake.Add -> take.line
        is MemberTake.PushBack -> take.line
        is MemberTake.React -> null
    }

/** The one call's answer, applied to the members who read the lead ([RoomSelector.afterLead]). */
data class AfterLead(
    /** Members with a line (an add or a push back), at most [RoomSelector.MAX_ADDS], in order: each gets a real turn. */
    val adds: Map<Uuid, String> = emptyMap(),
    /** Of [adds], the members whose line pushes back on the lead: the lead may answer one of them once. */
    val pushBacks: Set<Uuid> = emptySet(),
    /** Emoji, by member: on the lead's answer, or on his message for the members in [onOwner]. */
    val reactions: Map<Uuid, String> = emptyMap(),
    /** Of [reactions], the members whose emoji answers his message, not the lead's answer. */
    val onOwner: Set<Uuid> = emptySet(),
    /** Lines past the cap: a raised hand with its line, no call unless he lets it in. */
    val heldBack: Map<Uuid, String> = emptyMap(),
    /** Nothing to show: they sit this one out (he can still let them in). */
    val quiet: List<Uuid> = emptyList(),
)

/**
 * The room's fast-model calls about who speaks.
 *
 * Lead first (B2): once the lead has answered, ONE call reads the answer and says, for each other
 * member, an emoji, one line to add, one line pushing back, or nothing ([readPrompt], [parseTakes],
 * [afterLead]). Only a member with a line gets a real model call; the others never look busy. It
 * replaced a pick before the lead and one full call per member, most of them only to say PASS or
 * 👍. A push back also lets the lead answer it once (B3).
 *
 * Everyone at once: the pick ([prompt], [parse]) reads the message, a little of the conversation
 * and each member's role, and names the members with something to add.
 */
object RoomSelector {

    /** Below this many woken members a pick saves nothing worth the extra call. */
    const val MIN_WAVE = 3

    /** Lines the call after the lead may turn into real turns: a six-member room stays a conversation. */
    const val MAX_ADDS = 2

    private const val LEAD_MAX = 3_000

    /** The push-back verb as the call may spell it ("push_back" is the one asked for). */
    private val PUSH_BACK_KEYS = listOf("push_back", "push back", "pushback", "push-back")

    private const val MESSAGE_MAX = 1_200
    private const val RECENT_MAX = 300
    private const val ROLE_MAX = 120

    data class Candidate(
        val name: String,
        val role: String,
        val voice: RoomVoice,
        /** Own memories that match the message ([RoomPrivateRecall]); 0 = none or unknown. */
        val privateHits: Int = 0,
    )

    /** An unaddressed message that wakes [MIN_WAVE] or more members at once. */
    fun worthPicking(wakes: List<RoomWake>): Boolean =
        wakes.size >= MIN_WAVE && wakes.all { it.reason == WakeReason.WAVE }

    /**
     * The pick, with the member who knows most about this message from its own memory added when
     * the pick left it out: the pick reads roles and names, recall reads his history. Null (let
     * everyone answer) stays null.
     */
    fun preferPrivate(picked: Set<Uuid>?, privateHits: Map<Uuid, Int>): Set<Uuid>? {
        if (picked == null) return null
        val best = privateHits.entries.filter { it.value > 0 }.maxByOrNull { it.value }?.key ?: return picked
        return if (best in picked) picked else picked + best
    }

    /** [members] with those holding the most private hits first; ties keep their order (a lead choice). */
    fun rankByPrivate(members: List<Uuid>, privateHits: Map<Uuid, Int>): List<Uuid> =
        members.sortedByDescending { privateHits[it] ?: 0 }

    fun prompt(
        ownerName: String,
        message: String,
        /** The last few messages before [message], oldest first: speaker name and text. */
        recent: List<Pair<String, String>>,
        candidates: List<Candidate>,
    ): String = buildString {
        val owner = RoomOwnerName.label(ownerName)
        append("You choose who answers in a group chat between $owner and several AI agents. ")
        append("$owner wrote a new message to everyone. Pick the agents who have something useful and ")
        append("different to add, judged by their roles and the conversation: usually one or two, ")
        append("more only when the message asks for several views. For small talk or thanks pick one. ")
        append("An agent marked quiet is picked only for something only it would know.")
        if (candidates.any { it.privateHits > 0 }) {
            append(" An agent marked \"remembers\" has its own memories of $owner that fit this message and the others lack: prefer it.")
        }
        append("\n\nAgents:\n")
        candidates.forEach { c ->
            append("- ").append(c.name)
            if (c.role.isNotBlank()) append(": ").append(c.role.trim().take(ROLE_MAX))
            if (c.voice == RoomVoice.QUIET) append(" (quiet)")
            if (c.voice == RoomVoice.CHATTY) append(" (chatty)")
            if (c.privateHits > 0) append(" (remembers)")
            append('\n')
        }
        if (recent.isNotEmpty()) {
            append("\nEarlier in the chat:\n")
            recent.forEach { (who, text) ->
                append(who.ifBlank { "Someone" }).append(": ").append(text.replace('\n', ' ').trim().take(RECENT_MAX)).append('\n')
            }
        }
        append("\nNew message from $owner:\n").append(message.trim().take(MESSAGE_MAX)).append("\n\n")
        append("Answer with JSON only: {\"answer\": [\"Name\", ...]}")
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * The members picked, or null when the answer cannot be read or names nobody in the room
     * (then everyone answers, as before). An empty list is a valid pick of nobody.
     */
    fun parse(raw: String, byName: Map<String, Uuid>): Set<Uuid>? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val names = try {
            val obj = json.parseToJsonElement(raw.substring(start, end + 1)) as? JsonObject ?: return null
            val list = obj["answer"] as? JsonArray ?: return null
            list.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        } catch (unreadable: IllegalArgumentException) {
            return null
        }
        if (names.isEmpty()) return emptySet()
        val lookup = byName.entries.associate { (name, id) -> name.trim().lowercase() to id }
        val picked = names.mapNotNull { lookup[it.trim().removePrefix("@").trim().lowercase()] }.toSet()
        return picked.ifEmpty { null }
    }

    // ---- lead first: the one call after the lead's answer ----

    fun readPrompt(
        ownerName: String,
        /** His message to the room. */
        message: String,
        leadName: String,
        leadAnswer: String,
        /** The last few messages before [message], oldest first: speaker name and text. */
        recent: List<Pair<String, String>>,
        /** The members who read the answer (never the lead). */
        candidates: List<Candidate>,
    ): String = buildString {
        val owner = RoomOwnerName.label(ownerName)
        val lead = leadName.ifBlank { "The lead" }
        append("You read a group chat between $owner and several AI agents. $owner wrote to everyone, $lead answered first, ")
        append("and the other agents have just read $lead's answer. For each of them, decide what it does now, judged by its role:\n")
        append("- add: it has something new and useful that $lead left out. Write the one point it would make, as one short line (under 20 words).\n")
        append("- push back: it disagrees with $lead, for a reason. Write where and why, as one short line (under 20 words).\n")
        append("- react: nothing new, but one emoji says something (👍 agree, ❤️ warm, 😂 funny, 🤔 doubtful, 😮 surprised, 👋 hello back). ")
        append("It goes on $lead's answer; when it answers $owner's own message instead (a 👋 back to a greeting, a 😂 at his joke), add \"to\": \"$owner\".\n")
        append("- nothing: leave it out.\n")
        append("Most agents react or stay out; at most $MAX_ADDS add or push back, and only when it is clearly worth $owner's time. ")
        append("An agent marked quiet adds only for something only it would know.")
        if (candidates.any { it.privateHits > 0 }) {
            append(" An agent marked \"remembers\" has its own memories of $owner that fit this message and the others lack: if they bear on it, let it add.")
        }
        append("\n\nAgents:\n")
        candidates.forEach { c ->
            append("- ").append(c.name)
            if (c.role.isNotBlank()) append(": ").append(c.role.trim().take(ROLE_MAX))
            if (c.voice == RoomVoice.QUIET) append(" (quiet)")
            if (c.voice == RoomVoice.CHATTY) append(" (chatty)")
            if (c.privateHits > 0) append(" (remembers)")
            append('\n')
        }
        if (recent.isNotEmpty()) {
            append("\nEarlier in the chat:\n")
            recent.forEach { (who, text) ->
                append(who.ifBlank { "Someone" }).append(": ").append(text.replace('\n', ' ').trim().take(RECENT_MAX)).append('\n')
            }
        }
        append("\n$owner's message:\n").append(message.trim().take(MESSAGE_MAX)).append("\n\n")
        append("$lead's answer:\n").append(leadAnswer.trim().take(LEAD_MAX)).append("\n\n")
        append("Answer with JSON only: a list with one entry per agent that adds, pushes back or reacts, each ")
        append("{\"member\": \"<name>\", \"react\": \"<one emoji>\"} (or with \"to\": \"$owner\"), {\"member\": \"<name>\", \"add\": \"<one line>\"} ")
        append("or {\"member\": \"<name>\", \"push_back\": \"<one line>\"}. ")
        append("An empty list [] means nobody.")
    }

    /**
     * [parseTakes], or null when the answer cannot be read at all (no entry for anyone and no empty
     * list): then nobody decided anything, and each member decides in its own turn (B3).
     */
    fun parseTakesOrNull(raw: String, members: Map<Uuid, String>, ownerName: String = ""): Map<Uuid, MemberTake>? {
        val takes = parseTakes(raw, members, ownerName)
        return takes.takeIf { it.isNotEmpty() || EMPTY_LIST.containsMatchIn(raw) }
    }

    private val EMPTY_LIST = Regex("\\[\\s*]")

    /** How the call may say a reaction answers his message, besides his name. */
    private val OWNER_WORDS = setOf("owner", "the owner", "user", "the user", "him")

    /**
     * Each member's take in the call's answer, in the order given. Tolerant: code fences, text
     * around the JSON, a wrapping object, a single entry, a cut-off answer (every finished entry
     * counts), a name in any case or with "@", or a member's id. A member not in [members] (the
     * lead, a stranger) is ignored; a member named twice keeps its first usable take; in one entry
     * a push back wins over an add, and a line over an emoji; an emoji must be exactly one, and is
     * kept in its reaction form ([EmojiText.reaction]: no skin tone). An emoji whose "to" is
     * [ownerName] answers his message ([MemberTake.React.toOwner]). Anything unreadable gives
     * nothing.
     */
    fun parseTakes(raw: String, members: Map<Uuid, String>, ownerName: String = ""): Map<Uuid, MemberTake> {
        val byName = members.entries.associate { (id, name) -> name.trim().lowercase() to id }
        val takes = LinkedHashMap<Uuid, MemberTake>()
        entries(raw).forEach { entry ->
            val who = (entry["member"] as? JsonPrimitive)?.contentOrNull?.trim()?.removePrefix("@")?.trim()
                ?: return@forEach
            val member = byName[who.lowercase()] ?: members.keys.firstOrNull { it.toString().equals(who, ignoreCase = true) }
                ?: return@forEach
            if (member in takes) return@forEach
            fun lineAt(key: String) = (entry[key] as? JsonPrimitive)?.contentOrNull?.let(RoomPass::gist)?.takeIf { it.isNotBlank() }
            val pushBack = PUSH_BACK_KEYS.firstNotNullOfOrNull(::lineAt)
            val line = lineAt("add")
            val emoji = (entry["react"] as? JsonPrimitive)?.contentOrNull
                ?.let { EmojiText.onlyEmoji(it, max = 1)?.single() }
                ?.let(EmojiText::reaction)
            val take = when {
                pushBack != null -> MemberTake.PushBack(pushBack)
                line != null -> MemberTake.Add(line)
                emoji != null -> MemberTake.React(emoji, toOwner = toOwner((entry["to"] as? JsonPrimitive)?.contentOrNull, ownerName))
                else -> null
            }
            if (take != null) takes[member] = take
        }
        return takes
    }

    private fun toOwner(to: String?, ownerName: String): Boolean {
        val who = to?.trim()?.removePrefix("@")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        return who in OWNER_WORDS || (ownerName.isNotBlank() && who == ownerName.trim().lowercase())
    }

    /**
     * What each of [candidates] does after the lead: a line, an add or a push back alike (the
     * first [maxAdds] in the call's order, the member who remembers most about this first, since
     * only it knows what it knows), an emoji, a line held back as a raised hand (past the cap), or
     * nothing.
     */
    fun afterLead(
        candidates: List<Uuid>,
        takes: Map<Uuid, MemberTake>,
        privateHits: Map<Uuid, Int> = emptyMap(),
        maxAdds: Int = MAX_ADDS,
    ): AfterLead {
        val mine = takes.filterKeys { it in candidates }
        val lines = mine.mapNotNull { (id, take) -> take.line?.let { id to it } }
        val best = privateHits.entries.filter { it.value > 0 && mine[it.key]?.line != null }.maxByOrNull { it.value }?.key
        val ordered = lines.sortedByDescending { it.first == best }
        val adds = ordered.take(maxAdds).toMap(LinkedHashMap())
        return AfterLead(
            adds = adds,
            pushBacks = adds.keys.filterTo(LinkedHashSet()) { mine[it] is MemberTake.PushBack },
            reactions = mine.mapNotNull { (id, take) -> (take as? MemberTake.React)?.let { id to it.emoji } }.toMap(),
            onOwner = mine.filterValues { (it as? MemberTake.React)?.toOwner == true }.keys,
            heldBack = ordered.drop(maxAdds).toMap(LinkedHashMap()),
            quiet = candidates.filter { it !in mine },
        )
    }

    /** Every JSON object in [raw] that names a member, in order; a wrapper or a cut-off one is looked inside. */
    private fun entries(raw: String): List<JsonObject> {
        val found = mutableListOf<JsonObject>()
        var from = 0
        while (true) {
            val start = raw.indexOf('{', from)
            if (start < 0) break
            val end = closing(raw, start)
            val obj = end?.let {
                try {
                    json.parseToJsonElement(raw.substring(start, it + 1)) as? JsonObject
                } catch (unreadable: IllegalArgumentException) {
                    null
                }
            }
            if (end != null && obj != null && obj.containsKey("member")) {
                found += obj
                from = end + 1
            } else {
                from = start + 1
            }
        }
        return found
    }

    /** The index of the brace closing the one at [start], strings skipped; null when it never closes. */
    private fun closing(raw: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until raw.length) {
            val c = raw[i]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                inString -> Unit
                c == '{' -> depth++
                c == '}' -> if (--depth == 0) return i
            }
        }
        return null
    }
}
