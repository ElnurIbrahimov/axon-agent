package me.rerere.rikkahub.room

import java.util.Locale
import kotlin.uuid.Uuid

/** What a member's reply asks of the room. */
sealed interface HopDetection {
    data object None : HopDetection

    /** "@Rex can you check Saturday?": Rex answers next. */
    data class Hop(val target: Uuid, val sentence: String) : HopDetection

    /** "@Sam should I book it?": the room waits for the owner. */
    data class NeedsOwner(val question: String) : HopDetection
}

/**
 * Hand-offs between agents.
 *
 * A name with `@` is a hand-off only when the sentence asks something of that member: a question,
 * the mention opening the sentence ("@Juno, …"), or a request word ("can you", "check",
 * "yoxla", "проверь"…). "As @Rex said" and "thanks @Rex" are mentions, not requests: they never
 * wake anyone, which is what keeps three agents from thanking each other in a loop. A bare name
 * ("Leonie, back me up") asks the same way ([askedByName]).
 */
object RoomHop {

    private val PASSING_BEFORE = setOf(
        "as", "like", "per", "with", "thanks", "thank", "agree", "agreed", "according", "kimi", "ilə", "görə",
        "как", "согласен", "согласна", "спасибо", "gibi", "ile", "göre", "katılıyorum", "teşekkürler",
    )
    private val PASSING_AFTER = listOf(
        "said", "says", "mentioned", "noted", "suggested", "is right", "was right", "'s", "dedi", "dediyi",
        "qeyd etdi", "сказал", "сказала", "прав", "права", "dediği", "haklı",
    )
    private val REQUESTS = listOf(
        "can you", "could you", "would you", "will you", "please", "pls", "check", "verify", "confirm", "take",
        "handle", "look into", "look at", "your turn", "over to you", "what do you think", "thoughts", "your take",
        "zəhmət olmasa", "yoxla", "bax", "edə bilərsən", "nə düşünürsən", "sən nə deyirsən", "можешь", "можете",
        "посмотри", "проверь", "пожалуйста", "что думаешь", "твоё мнение", "bakar mısın", "kontrol et", "lütfen",
        "ne dersin", "ne düşünüyorsun",
    )
    private val OWNER_ALIASES = setOf("you", "owner")
    private val CODE = Regex("```[\\s\\S]*?```|`[^`\\n]*`")
    private val SENTENCE_END = charArrayOf('.', '!', '?', '…', '\n')

    fun detect(
        reply: String,
        speaker: Uuid,
        members: List<Uuid>,
        names: Map<Uuid, String>,
        ownerName: String,
    ): HopDetection {
        if (reply.isBlank()) return HopDetection.None
        val text = spoken(reply)
        val withoutMentions = text.replace(Regex("@\\S+"), " ")
        if (RoomAck.isAckOnly(withoutMentions, rosterNames = names.values, ownerName = ownerName) ||
            isAgreeOnly(withoutMentions)
        ) {
            return HopDetection.None
        }
        ownerQuestion(text, ownerName)?.let { return HopDetection.NeedsOwner(it) }
        val mentions = RoomMention.mentions(text, members, names)
        for (mention in mentions) {
            val target = mention.member ?: continue
            if (target == speaker) continue
            val sentence = sentenceAround(text, mention.start, mention.end)
            if (isPassing(text, mention.start, mention.end)) continue
            if (asksSomething(sentence, text, mention.start)) return HopDetection.Hop(target, sentence.trim().take(SENTENCE_MAX))
        }
        return byName(text, speaker, members, names).firstOrNull() ?: HopDetection.None
    }

    /**
     * The members [speaker] asks by bare name in [reply], in text order: "Leonie, back me up",
     * "what do you think, Vera?", "Leoni?". A name called where people call one ([RoomVocative])
     * asks when its sentence is a question or a request, or a comma follows the name. "As Leonie
     * said", "thanks Leonie", "Leonie's idea" and "Leonie makes a good point" ask nobody.
     */
    fun askedByName(reply: String, speaker: Uuid, members: List<Uuid>, names: Map<Uuid, String>): List<HopDetection.Hop> =
        if (reply.isBlank()) emptyList() else byName(spoken(reply), speaker, members, names)

    /** [reply] with code and quoted lines blanked out: they are not the speaker's own requests. */
    private fun spoken(reply: String): String = CODE.replace(reply) { " ".repeat(it.value.length) }
        .lines()
        .joinToString("\n") { line -> if (line.trimStart().startsWith(">")) " ".repeat(line.length) else line }

    private fun byName(text: String, speaker: Uuid, members: List<Uuid>, names: Map<Uuid, String>): List<HopDetection.Hop> {
        val asked = mutableListOf<HopDetection.Hop>()
        var from = 0
        while (from < text.length) {
            val to = text.indexOfAny(SENTENCE_END, from).let { if (it < 0) text.length else it + 1 }
            val sentence = text.substring(from, to)
            RoomVocative.calls(sentence, members, names).forEach { call ->
                val start = from + call.start
                val end = from + call.end
                // An "@Name" was judged as a mention already.
                val asks = call.member != speaker && text.getOrNull(start - 1) != '@' &&
                    asked.none { it.target == call.member } && !isPassing(text, start, end) && asksByName(sentence, text, end)
                if (asks) asked += HopDetection.Hop(call.member, sentence.trim().take(SENTENCE_MAX))
            }
            from = to
        }
        return asked
    }

    private fun asksByName(sentence: String, text: String, nameEnd: Int): Boolean {
        if (sentence.contains('?') || sentence.contains('？')) return true
        val low = sentence.lowercase(Locale.ROOT)
        if (REQUESTS.any { low.contains(it) }) return true
        val after = text.substring(nameEnd).trimStart(' ', '\t')
        return after.startsWith(',') || after.startsWith('，')
    }

    /** "agreed", "+1", "same", "exactly": a reply that only agrees. */
    fun isAgreeOnly(text: String): Boolean {
        val words = text.lowercase(Locale.ROOT)
            .map { c -> if (c.isLetterOrDigit() || c == '+' || c.isWhitespace()) c else ' ' }
            .joinToString("")
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        return words.isNotEmpty() && words.size <= AGREE_MAX && words.all { it in AGREE }
    }

    private val AGREE = setOf(
        "agree", "agreed", "same", "exactly", "+1", "this", "yes", "true", "right", "razıyam", "düzdür",
        "согласен", "согласна", "точно", "да", "katılıyorum", "aynen", "doğru",
    )

    private fun ownerQuestion(text: String, ownerName: String): String? {
        val handles = (OWNER_ALIASES + ownerName.trim().lowercase(Locale.ROOT)).filter { it.isNotEmpty() }
        var index = text.indexOf('@')
        while (index >= 0) {
            val word = text.substring(index + 1).takeWhile { it.isLetterOrDigit() || it == '_' }.lowercase(Locale.ROOT)
            val blocked = index > 0 && text[index - 1].isLetterOrDigit()
            if (!blocked && word.isNotEmpty() && word in handles) {
                return sentenceAround(text, index, index + 1 + word.length).trim().take(SENTENCE_MAX)
            }
            index = text.indexOf('@', index + 1)
        }
        return null
    }

    private fun sentenceAround(text: String, start: Int, end: Int): String {
        val from = text.lastIndexOfAny(SENTENCE_END, (start - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val to = text.indexOfAny(SENTENCE_END, end).let { if (it < 0) text.length else it + 1 }
        return text.substring(from, to)
    }

    private fun isPassing(text: String, start: Int, end: Int): Boolean {
        // Only this sentence's words; letters in any script (a regex word class is ASCII-only on
        // the desktop JVM).
        val sentenceStart = text.lastIndexOfAny(SENTENCE_END, (start - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val before = text.substring(sentenceStart, start).lowercase(Locale.ROOT)
            .map { c -> if (c.isLetterOrDigit() || c == '\'') c else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
        if (before.takeLast(3).any { it in PASSING_BEFORE }) return true
        val after = text.substring(end).lowercase(Locale.ROOT).trimStart()
        return PASSING_AFTER.any { after.startsWith(it) }
    }

    private fun asksSomething(sentence: String, text: String, mentionStart: Int): Boolean {
        if (sentence.contains('?') || sentence.contains('？')) return true
        // The mention opens the sentence: "@Juno, …" / "@Juno check …".
        val sentenceStart = text.lastIndexOfAny(SENTENCE_END, (mentionStart - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        if (text.substring(sentenceStart, mentionStart).isBlank()) return true
        val low = sentence.lowercase(Locale.ROOT)
        return REQUESTS.any { low.contains(it) }
    }

    private const val SENTENCE_MAX = 160
    private const val AGREE_MAX = 6
}

/**
 * Who may hand off to whom within one owner message: at most [budget] hops, at most two between
 * any pair (A asks B, B asks back, then they must stop), no repeat of the same request, and never
 * to someone already queued or waiting on the owner.
 */
class RoomHopGuard(val budget: Int = RoomConfig.MAX_HOPS) {
    private var used = 0
    private val pairs = HashMap<Set<Uuid>, Int>()
    private val asked = HashMap<Uuid, MutableList<String>>()

    val hopsUsed: Int get() = used
    val exhausted: Boolean get() = used >= budget

    fun admit(from: Uuid, to: Uuid, sentence: String, busy: Set<Uuid>): Boolean {
        if (from == to || to in busy) return false
        val pair = setOf(from, to)
        if ((pairs[pair] ?: 0) >= PAIR_LIMIT) return false
        val previous = asked[to].orEmpty()
        if (previous.any { RoomSimilarity.isNearDuplicate(sentence, it) }) return false
        return true
    }

    /** Records a hop that is about to run. */
    fun spend(from: Uuid, to: Uuid, sentence: String) {
        used++
        val pair = setOf(from, to)
        pairs[pair] = (pairs[pair] ?: 0) + 1
        asked.getOrPut(to) { mutableListOf() } += sentence
    }

    /** These two may not hand off to each other again for this message. */
    fun pairUsedUp(a: Uuid, b: Uuid): Boolean = (pairs[setOf(a, b)] ?: 0) >= PAIR_LIMIT

    /** "Let them continue": three more hops; repeats are still refused. */
    fun extend() {
        used = 0
        pairs.clear()
    }

    private companion object {
        const val PAIR_LIMIT = 2
    }
}

/**
 * The guard of a round that left hand-offs for "Let them continue". The continued hops run under
 * that same guard, extended, so a request already asked is still refused; every round used to
 * start a fresh guard and forget what had been asked.
 */
class ContinueGuards {
    private val guards = java.util.concurrent.ConcurrentHashMap<Uuid, RoomHopGuard>()

    fun keep(conversationId: Uuid, guard: RoomHopGuard) {
        guards[conversationId] = guard
    }

    fun drop(conversationId: Uuid) {
        guards.remove(conversationId)
    }

    /** [continuing]: the round runs left-over hand-offs. Otherwise a fresh guard of [budget] hops. */
    fun guardFor(conversationId: Uuid, continuing: Boolean, budget: Int = RoomConfig.MAX_HOPS): RoomHopGuard {
        val kept = guards.remove(conversationId)
        return if (continuing && kept != null) kept.also { it.extend() } else RoomHopGuard(budget)
    }
}
