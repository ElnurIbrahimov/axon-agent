package me.rerere.rikkahub.room

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.uuid.Uuid

/**
 * Split decisions: when the owner asked the room to choose and the agents who answered want
 * different things, one cheap judge call names the positions and the owner picks one. Pure here;
 * the call itself is ChatRoomSplit.
 */
object RoomSplit {

    /** One side of a split: who holds it and the gist (and the reply that says it). */
    data class Position(val member: Uuid, val gist: String, val messageId: Uuid)

    private val CHOICE_WORDS = listOf(
        " or ", "which", "should", "better", " vs", "versus", "prefer", "choose", "pick",
        "yoxsa", "hansı", "hansi", "daha yaxşı", " или ", "какой", "какая", "какое", "лучше", "выбрать",
        "yoksa", "hangisi", "daha iyi", " mı", " mi ",
    )

    /** A question that asks for a choice ("Gabala or Sheki?", "which hotel should we book?"). */
    fun looksLikeChoice(text: String): Boolean {
        val lower = " " + text.lowercase().replace('\n', ' ') + " "
        if ('?' !in lower && '？' !in lower) return false
        return CHOICE_WORDS.any { it in lower }
    }

    fun prompt(question: String, answers: List<Pair<String, String>>): String = buildString {
        append("The owner asked a group of agents: \"").append(question.take(QUESTION_MAX)).append("\"\n\n")
        answers.forEach { (name, text) ->
            append("Answer from ").append(name).append(":\n").append(text.take(ANSWER_MAX)).append("\n\n")
        }
        append("Do these answers recommend different options? Reply with JSON only, no prose:\n")
        append("{\"split\": true|false, \"positions\": [{\"by\": \"<name>\", \"gist\": \"<the option it backs, max 12 words>\"}]}\n")
        append("split is true only when at least two answers back clearly different options. Use the names exactly as given.")
    }

    /** The judge's verdict as positions, or empty when it saw no split (or answered nonsense). */
    fun parse(raw: String, byName: Map<String, Pair<Uuid, Uuid>>): List<Position> {
        val json = raw.substringAfter("{", "").let { if (it.isEmpty()) return emptyList() else "{$it" }.substringBeforeLast("}") + "}"
        val obj = try {
            Json.parseToJsonElement(json) as? JsonObject
        } catch (bad: Exception) {
            null
        } ?: return emptyList()
        if (obj["split"]?.jsonPrimitive?.booleanOrNull != true) return emptyList()
        val positions = (obj["positions"] as? JsonArray).orEmpty().mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val name = o["by"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val gist = o["gist"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().take(GIST_MAX)
            val (member, message) = byName.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value ?: return@mapNotNull null
            if (gist.isEmpty()) null else Position(member, gist, message)
        }.distinctBy { it.member }
        return if (positions.size >= 2) positions else emptyList()
    }

    const val GIST_MAX = 100
    private const val QUESTION_MAX = 400
    private const val ANSWER_MAX = 700
}
