package me.rerere.rikkahub.eval.room

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Locale

/** One visible reply as the judge read it, against the replies before it. */
internal data class ReplyVerdict(val newIdeas: Int, val repeats: Boolean, val disagrees: Boolean)

/** The judge's reading of one round: each visible reply, and how useful the round was (1-10). */
internal data class RoundVerdict(val replies: List<ReplyVerdict>, val useful: Int?)

/** One question through one setup of the room bench. */
internal data class RoundRecord(
    val question: String,
    /** The replies he would see, in the order they appeared: speaker name to text. */
    val replies: List<Pair<String, String>>,
    val passed: Int = 0,
    val reacted: Int = 0,
    /** Replies today's lexical filter folded as near-copies (never shown as bubbles). */
    val folded: Int = 0,
    val failed: Int = 0,
    /** Send to the first visible word, in ms; null when nobody said anything. */
    val firstWordMs: Long? = null,
    /** The round's price; null when no call in it could be priced. */
    val usd: Double? = null,
    val tokens: Long = 0,
    val verdict: RoundVerdict? = null,
)

/** A setup's numbers over every question it answered. */
internal data class SetupScore(
    val rounds: Int,
    val judged: Int,
    val replies: Int,
    /** Of the replies after the first in a round: the share that mostly repeat an earlier one. */
    val repeatRate: Double,
    val ideasPerReply: Double,
    /** Of the replies after the first in a round: the share that disagree with or correct an earlier one. */
    val disagreementRate: Double,
    val medianFirstWordMs: Long?,
    val usdPerQuestion: Double?,
    val useful: Double,
    val passed: Int,
    val reacted: Int,
    val folded: Int,
    val failed: Int,
)

/** The pure half of the room bench (RoomBenchEval): the judge's prompt and answer, and the scores. */
internal object RoomBenchScore {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun judgePrompt(question: String, replies: List<Pair<String, String>>): String = buildString {
        append("You are grading a group chat where AI assistants answered one person's message.\n\n")
        append("Message:\n").append(question.trim()).append("\n\n")
        append("Replies, in the order they appeared:\n")
        replies.forEachIndexed { index, (name, text) ->
            append('[').append(index + 1).append("] ").append(name).append(": ")
            append(text.replace('\n', ' ').trim().take(REPLY_MAX)).append('\n')
        }
        append("\nJudge each reply only against the replies BEFORE it:\n")
        append("- \"new\": how many distinct useful ideas, facts or suggestions it adds that no earlier reply made (0 if none);\n")
        append("- \"repeat\": true if most of it says what an earlier reply already said (in other words counts too);\n")
        append("- \"disagree\": true if it explicitly disagrees with or corrects an earlier reply.\n")
        append("The first reply has nothing before it: repeat and disagree are false.\n")
        append("Then \"useful\": 1-10, how useful all the replies together are to the person.\n")
        append("Answer with JSON only, one entry per reply in order: ")
        append("{\"replies\":[{\"new\":2,\"repeat\":false,\"disagree\":false}],\"useful\":7}")
    }

    /** The judge's verdict, or null when its answer is unreadable or does not cover [count] replies. */
    fun parse(raw: String, count: Int): RoundVerdict? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val root = try {
            json.parseToJsonElement(raw.substring(start, end + 1)) as? JsonObject
        } catch (unreadable: IllegalArgumentException) {
            null
        } ?: return null
        val entries = (root["replies"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: return null
        if (entries.size != count) return null
        val replies = entries.mapIndexed { index, entry ->
            val first = index == 0
            ReplyVerdict(
                newIdeas = (entry["new"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, MAX_IDEAS) ?: 0,
                repeats = !first && flag(entry["repeat"]),
                disagrees = !first && flag(entry["disagree"]),
            )
        }
        val useful = (root["useful"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..10 }
        return RoundVerdict(replies, useful)
    }

    private fun flag(element: kotlinx.serialization.json.JsonElement?): Boolean {
        val primitive = element as? JsonPrimitive ?: return false
        return primitive.booleanOrNull ?: primitive.content.trim().equals("true", ignoreCase = true)
    }

    fun score(rounds: List<RoundRecord>): SetupScore {
        val judged = rounds.mapNotNull { it.verdict }
        val later = judged.flatMap { it.replies.drop(1) }
        val all = judged.flatMap { it.replies }
        val firstWords = rounds.mapNotNull { it.firstWordMs }.sorted()
        val median = when {
            firstWords.isEmpty() -> null
            firstWords.size % 2 == 1 -> firstWords[firstWords.size / 2]
            else -> (firstWords[firstWords.size / 2 - 1] + firstWords[firstWords.size / 2]) / 2
        }
        val priced = rounds.mapNotNull { it.usd }
        val useful = judged.mapNotNull { it.useful }
        return SetupScore(
            rounds = rounds.size,
            judged = judged.size,
            replies = rounds.sumOf { it.replies.size },
            repeatRate = ratio(later.count { it.repeats }, later.size),
            ideasPerReply = ratio(all.sumOf { it.newIdeas }, all.size),
            disagreementRate = ratio(later.count { it.disagrees }, later.size),
            medianFirstWordMs = median,
            usdPerQuestion = priced.takeIf { it.isNotEmpty() }?.average(),
            useful = if (useful.isEmpty()) Double.NaN else useful.average(),
            passed = rounds.sumOf { it.passed },
            reacted = rounds.sumOf { it.reacted },
            folded = rounds.sumOf { it.folded },
            failed = rounds.sumOf { it.failed },
        )
    }

    /** The comparison table, one row per setup. */
    fun table(scores: List<Pair<String, SetupScore>>): String = buildString {
        append("| setup | questions (judged) | replies shown | repeat rate | new ideas / reply | disagreement | first word (median) | cost / question | useful (1-10) | passed / reacted / folded / failed |\n")
        append("|---|---|---|---|---|---|---|---|---|---|\n")
        scores.forEach { (setup, s) ->
            append("| ").append(setup)
            append(" | ").append(s.rounds).append(" (").append(s.judged).append(')')
            append(" | ").append(s.replies)
            append(" | ").append(percent(s.repeatRate))
            append(" | ").append(decimal(s.ideasPerReply))
            append(" | ").append(percent(s.disagreementRate))
            append(" | ").append(s.medianFirstWordMs?.let { String.format(Locale.ROOT, "%.1f s", it / 1000.0) } ?: "n/a")
            append(" | ").append(s.usdPerQuestion?.let { String.format(Locale.ROOT, "$%.4f", it) } ?: "n/a")
            append(" | ").append(decimal(s.useful))
            append(" | ").append(s.passed).append(" / ").append(s.reacted).append(" / ").append(s.folded).append(" / ").append(s.failed)
            append(" |\n")
        }
    }

    /**
     * A model's family from its id, for the "judge from another family" check: the vendor prefix
     * and version are dropped ("anthropic/claude-sonnet-4.5" -> "claude", "deepseek-chat" -> "deepseek").
     */
    fun familyOf(modelId: String): String {
        val name = modelId.substringAfterLast('/').lowercase(Locale.ROOT)
        val head = name.takeWhile { it.isLetter() }
        return head.ifEmpty { name }
    }

    private fun ratio(part: Int, whole: Int): Double = if (whole == 0) Double.NaN else part.toDouble() / whole

    private fun percent(x: Double): String = if (x.isNaN()) "n/a" else String.format(Locale.ROOT, "%.0f%%", x * 100)

    private fun decimal(x: Double): String = if (x.isNaN()) "n/a" else String.format(Locale.ROOT, "%.2f", x)

    private const val REPLY_MAX = 1_500
    private const val MAX_IDEAS = 20
}
