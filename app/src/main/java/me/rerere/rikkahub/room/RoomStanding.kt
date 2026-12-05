package me.rerere.rikkahub.room

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Where the room stands after a round where several members spoke: what they agree on, what is
 * still disputed, what waits on someone. Written by one fast-model call and given to every member
 * in its next turn, so settled points are not argued again and open ones are not forgotten.
 */
@Serializable
data class RoomStanding(
    val agreed: String = "",
    val disputed: String = "",
    val open: String = "",
    /** The owner message whose round this describes. */
    val anchorId: String? = null,
) {
    val isEmpty: Boolean get() = agreed.isBlank() && disputed.isBlank() && open.isBlank()

    /** They really disagree: [disputed] says something, not "none" in other words. */
    val disagrees: Boolean
        get() {
            val said = disputed.trim().trim('.', '!', '。', ' ').lowercase()
            return said.isNotEmpty() && said !in NOTHING && NOTHING_SAID.none { it.matches(said) }
        }

    /** The lines a member's turn shows, or blank when there is nothing to say. */
    fun renderForCue(): String = buildString {
        if (agreed.isNotBlank()) append("- Agreed: ").append(agreed.trim()).append('\n')
        if (disputed.isNotBlank()) append("- Disputed: ").append(disputed.trim()).append('\n')
        if (open.isNotBlank()) append("- Waiting on: ").append(open.trim()).append('\n')
    }.trimEnd()

    companion object {
        private const val FIELD_MAX = 160
        private const val ANSWER_MAX = 600

        /** "Nothing" as the fast model writes it when it fills a field it was told to leave empty. */
        private val NOTHING = setOf(
            "无", "没有", "暂无", "无分歧", "没有分歧", "yok", "heç nə", "heç biri", "нет", "ничего", "нет разногласий",
        )
        private val NOTHING_SAID = listOf(
            Regex("[-–—_/]+"),
            Regex("(none|nothing|nobody|n/?a|nil|null|no)( (yet|so far|really|disputed|open))?"),
            Regex("no (real |clear |open |major )?(disagreements?|disputes?)( (yet|so far))?"),
        )
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun prompt(
            ownerName: String,
            question: String,
            /** Member name and what it answered this round. */
            answers: List<Pair<String, String>>,
            previous: RoomStanding?,
        ): String = buildString {
            val owner = RoomOwnerName.label(ownerName)
            append("Several AI agents answered $owner in a group chat. Say where the discussion stands, ")
            append("in very short phrases with names: what they agree on, what they still disagree on, ")
            append("and what is waiting on someone ($owner or an agent). Leave a field empty when there is ")
            append("nothing for it. Do not add opinions of your own.\n\n")
            if (previous != null && !previous.isEmpty) {
                append("Where it stood before:\n").append(previous.renderForCue()).append("\n\n")
            }
            append("$owner asked:\n").append(question.trim().take(ANSWER_MAX)).append("\n\nAnswers:\n")
            answers.forEach { (name, text) ->
                append(name.ifBlank { "An agent" }).append(": ").append(text.replace('\n', ' ').trim().take(ANSWER_MAX)).append('\n')
            }
            append("\nAnswer with JSON only: {\"agreed\": \"...\", \"disputed\": \"...\", \"open\": \"...\"}")
        }

        /** The standing in [raw], or null when it cannot be read. */
        fun parse(raw: String, anchorId: String?): RoomStanding? {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val obj = try {
                json.parseToJsonElement(raw.substring(start, end + 1)) as? JsonObject ?: return null
            } catch (unreadable: IllegalArgumentException) {
                return null
            }
            fun field(key: String) = ((obj[key] as? JsonPrimitive)?.contentOrNull ?: "").trim().take(FIELD_MAX)
            return RoomStanding(field("agreed"), field("disputed"), field("open"), anchorId)
        }
    }
}
