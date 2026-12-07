package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

/**
 * M7e - a room decides. The owner starts a message with "Decide:" (or "Qərar:" / "Решить:"); every
 * member answers on its own, at the same time (blind), in three lines: CHOICE, CONFIDENCE, WHY. The
 * round ends with a tally card, and the option the owner picks goes to the decision journal with a
 * day to check how it turned out.
 */
object RoomDecide {
    /** The cue note that turns an @everyone wake into a blind vote. */
    const val NOTE = "decide"

    private val PREFIX = Regex(
        "^\\s*(/?decide|qərar|реши(ть|м))\\s*[:\\-–]\\s*",
        RegexOption.IGNORE_CASE,
    )

    /** What armed Decide puts before the question when it is sent (read in every language). */
    const val STARTER = "Decide: "

    /**
     * The composer after the closing line's Decide chip, which arms Decide: the round's question
     * at the start, with whatever he had typed kept after it. A draft that is a vote already keeps
     * its own question (armed Decide carries the "Decide:"); a second tap does not stack it.
     */
    fun draft(question: String, existing: String): String {
        val typed = existing.trim()
        if (isQuestion(typed)) return question(typed)
        val asked = question.trim()
        if (typed.startsWith(asked)) return typed
        return listOf(asked, typed).filter { it.isNotEmpty() }.joinToString(" ")
    }

    fun isQuestion(text: String): Boolean = PREFIX.containsMatchIn(text)

    fun question(text: String): String = text.replace(PREFIX, "").trim()

    fun cue(owner: String): String =
        "$owner asked the room to decide. Answer on your own: do not read or wait for your colleagues' answers. " +
            "Reply in exactly three lines and nothing else:\n" +
            "CHOICE: <the option you pick, in a few words>\n" +
            "CONFIDENCE: <0-100>%\n" +
            "WHY: <one sentence>\n" +
            RoomPreamble.MUST_ANSWER

    data class Vote(val choice: String, val confidence: Int?, val why: String?)

    /** One option of the tally: how many picked it, how sure they were on average, and why. */
    data class Option(val choice: String, val votes: Int, val meanConfidence: Int?, val reasons: List<String>)

    /**
     * [sameModel]: every vote came from one model, so they are samples of one opinion rather than
     * independent judgements; the card says so.
     */
    data class Tally(val question: String, val voters: Int, val options: List<Option>, val sameModel: Boolean = false)

    // Bold labels ("**CHOICE:**") are common: the stars may sit on either side of the colon.
    private val CHOICE = Regex("(?im)^\\s*\\**choice\\**\\s*:\\s*\\**\\s*(.+)$")
    private val CONFIDENCE = Regex("(?im)^\\s*\\**confidence\\**\\s*:\\s*\\**\\s*(\\d{1,3})")
    private val WHY = Regex("(?im)^\\s*\\**why\\**\\s*:\\s*\\**\\s*(.+)$")

    private fun clean(value: String) = value.trim().trim('*').trim()

    fun parseVote(text: String): Vote? {
        val choice = CHOICE.find(text)?.groupValues?.get(1)?.let(::clean)?.trimEnd('.')?.take(MAX_CHOICE)?.takeIf { it.isNotEmpty() } ?: return null
        val confidence = CONFIDENCE.find(text)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)
        return Vote(choice, confidence, WHY.find(text)?.groupValues?.get(1)?.let(::clean)?.take(MAX_WHY))
    }

    private fun key(choice: String) = choice.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), "").replace(Regex("\\s+"), " ").trim()

    private fun words(choice: String) = key(choice).split(' ').filter { it.isNotEmpty() }

    /**
     * Two choices name the same option when they match, or when one is the other with more words
     * after it: "Gabala" and "Gabala, closer to Baku" (the cue invites a few words per choice).
     */
    private fun sameOption(a: List<String>, b: List<String>): Boolean {
        if (a.isEmpty() || b.isEmpty()) return a == b
        val (short, long) = if (a.size <= b.size) a to b else b to a
        return long.take(short.size) == short
    }

    /** [items] grouped by the option they name ([sameOption]), each option where it first came. */
    private fun <T> byOption(items: List<T>, choiceOf: (T) -> String): List<List<T>> {
        val groups = mutableListOf<MutableList<T>>()
        items.forEach { item ->
            val mine = words(choiceOf(item))
            groups.firstOrNull { group -> group.any { sameOption(words(choiceOf(it)), mine) } }?.add(item)
                ?: groups.add(mutableListOf(item))
        }
        return groups
    }

    /** The shortest wording names an option; the first one on a tie. */
    private fun <T> optionName(group: List<T>, choiceOf: (T) -> String): String = choiceOf(group.minBy { words(choiceOf(it)).size })

    /** Who a vote is from: a room turn's member; an untagged message counts on its own. */
    private fun voterOf(message: UIMessage): String = message.speakerId?.toString() ?: "message:${message.id}"

    fun tally(question: String, votes: List<Vote>, sameModel: Boolean = false): Tally {
        val options = byOption(votes) { it.choice }.map { same ->
            val sure = same.mapNotNull { it.confidence }
            Option(
                choice = optionName(same) { it.choice },
                votes = same.size,
                meanConfidence = sure.takeIf { it.isNotEmpty() }?.average()?.toInt(),
                reasons = same.mapNotNull { it.why },
            )
        }.sortedWith(compareByDescending<Option> { it.votes }.thenByDescending { it.meanConfidence ?: -1 })
        return Tally(question, votes.size, options, sameModel)
    }

    /** A vote's outcome: the option the most members picked, and who picked it. */
    data class Pick(val choice: String, val members: List<Uuid>)

    /**
     * What a decide round settled on: the option most of [round]'s votes picked and who picked it,
     * read by the same rules as [tallies] (one vote per voter, its first; the same grouping and
     * wording), so for the same replies it agrees with the tally card. The two can differ when an
     * aside's line lands mid-vote: the tally card ends the vote at it, [round] may run past it. An
     * untagged reply's member is [hostId]. Null with no readable vote, or when two options tie at the top.
     */
    fun pick(round: List<UIMessage>, hostId: Uuid): Pick? {
        val votes = LinkedHashMap<String, Pair<UIMessage, Vote>>()
        round.filter { it.role == MessageRole.ASSISTANT }.forEach { message ->
            parseVote(message.toText())?.let { votes.putIfAbsent(voterOf(message), message to it) }
        }
        val ranked = byOption(votes.values.toList()) { it.second.choice }.sortedByDescending { it.size }
        val top = ranked.firstOrNull() ?: return null
        if (ranked.getOrNull(1)?.size == top.size) return null
        return Pick(choice = optionName(top) { it.second.choice }, members = top.map { it.first.speakerId ?: hostId }.distinct())
    }

    /**
     * Every decide round in [messages]: keyed by the id of the round's last answer (where the card
     * shows), the question and its tally. A round with no readable vote has no card.
     */
    fun tallies(messages: List<UIMessage>): Map<String, Tally> {
        val out = LinkedHashMap<String, Tally>()
        var question: String? = null
        // One vote per member: its first, blind answer. A later turn (a hand-off) has read the others.
        val votes = LinkedHashMap<String, Vote>()
        val models = mutableListOf<Uuid?>()
        var lastAnswer: String? = null
        fun close() {
            val q = question
            val last = lastAnswer
            if (q != null && last != null && votes.isNotEmpty()) {
                val sameModel = models.size >= 2 && models.none { it == null } && models.distinct().size == 1
                out[last] = tally(q, votes.values.toList(), sameModel)
            }
            question = null
            votes.clear()
            models.clear()
            lastAnswer = null
        }
        messages.forEach { message ->
            // An aside's line (it can land while a voter waits on an approval) ends no vote.
            if (RoomAside.isLine(message)) return@forEach
            when (message.role) {
                MessageRole.USER -> {
                    close()
                    val text = message.toText()
                    if (isQuestion(text)) question = question(text)
                }
                MessageRole.ASSISTANT -> if (question != null) {
                    parseVote(message.toText())?.let { vote ->
                        val voter = voterOf(message)
                        if (voter !in votes) {
                            votes[voter] = vote
                            models += message.modelId
                        }
                        lastAnswer = message.id.toString()
                    }
                }
                else -> Unit
            }
        }
        close()
        return out
    }

    private const val MAX_CHOICE = 80
    private const val MAX_WHY = 200
}
