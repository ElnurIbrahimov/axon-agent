package me.rerere.rikkahub.room

import java.text.Normalizer
import java.util.Locale

/**
 * "thanks!", "ok 👍", "çox sağ ol", "спасибо": a message that only acknowledges. In a room where
 * everyone answers, sending it to the whole roster would buy three "you're welcome"s; instead
 * nobody is woken and the last reply gets a heart. Covers English, Azerbaijani (with and without
 * its letters), Russian and Turkish.
 *
 * Deliberately narrow: "yes", "no", "go", "continue", "why" carry meaning and are never acks, and
 * anything with a question mark, a number, a link or an attachment is a real message.
 */
object RoomAck {

    private val PHRASES: List<List<String>> = listOf(
        // English
        "ok", "okay", "okey", "okie", "k", "kk", "alright", "all right", "sure", "got it", "gotcha", "noted",
        "understood", "roger", "cool", "nice", "great", "perfect", "awesome", "amazing", "love it", "thanks",
        "thank you", "thank u", "thx", "ty", "tysm", "thanks a lot", "thanks so much", "thank you so much",
        "many thanks", "cheers", "appreciate it", "nice one", "good job", "well done", "good", "fine", "np",
        "no problem", "sounds good", "makes sense", "fair enough", "wow",
        // Azerbaijani
        "sağ ol", "sağol", "sağ olun", "sağolun", "çox sağ ol", "çox sağol", "çox sağ olun", "təşəkkür",
        "təşəkkürlər", "təşəkkür edirəm", "çox təşəkkür", "çox təşəkkürlər", "oldu", "yaxşı", "əla", "super",
        "başa düşdüm", "aydındır", "aydın", "tamam", "afərin",
        // Azerbaijani typed without its letters
        "sag ol", "sagol", "cox sag ol", "cox sagol", "tesekkur", "tesekkurler", "tesekkur edirem", "ela",
        "yaxsi", "basa dusdum", "aydindir", "afarin",
        // Russian
        "спасибо", "спс", "пасиб", "спасибки", "спасибочки", "благодарю", "большое спасибо", "спасибо большое",
        "ок", "окей", "оке", "хорошо", "ладно", "понял", "поняла", "понятно", "ясно", "отлично", "супер", "класс",
        "круто", "ага", "угу", "норм",
        // Turkish
        "teşekkürler", "teşekkür ederim", "çok teşekkürler", "çok teşekkür ederim", "sağ olun", "eyvallah",
        "eyv", "tamamdır", "peki", "anladım", "süper", "harika", "güzel", "tşk", "tşkler", "eline sağlık",
        "cok tesekkurler", "anladim",
    ).map { phrase -> phrase.split(' ') }
        .distinct()
        .sortedByDescending { it.size }

    // No 👋: a wave is a greeting, and people wave back.
    private val ACK_EMOJI = setOf(
        "👍", "👌", "🙏", "❤", "♥", "💙", "💚", "💛", "🧡", "💜", "🤍", "🖤", "😂", "🤣", "😄", "😁", "😊", "🙂",
        "😀", "😆", "😅", "👏", "🔥", "💯", "✅", "✔", "🫡", "😘", "🥰", "😍", "🤝", "✌", "🎉", "🙌", "💪", "😎",
    )

    // "hi" alone is a greeting ([GREETING]); "hihi" is still a laugh.
    private val LAUGHTER = Regex("^(?:(?:ha|he|hi|ah|xa|ха|ах|хе){2,}h?|(?:ha|he|ah|xa|ха|ах|хе)h?|l+o+l+|lmao|kek)$")

    /** One-word greetings, letters repeated or not ("hii", "heyyy", "hellooo"). */
    private val GREETING = Regex(
        "^(?:h+i+|h+e+y+|h+e+l+o+|h+i+y+a+|h+e+y+a+|h+o+w+d+y+|y+o+|s+u+p+|g+m+|g+n+|n+i+g+h+t+|m+o+r+n+i+n+g+|" +
            "e+v+e+n+i+n+g+|g+o+o+d+n+i+g+h+t+|s+a+l+a+m+(?:l+a+r+)?|s+e+l+a+m+(?:l+a+r+)?|m+e+r+h+a+b+a+|" +
            "g+ü+n+a+y+d+ı+n+|g+u+n+a+y+d+i+n+|п+р+и+в+е+т+(?:и+к+)?|з+д+р+а+в+с+т+в+у+й+(?:т+е+)?|х+а+й+|" +
            "з+д+а+р+о+в+а+)$",
    )

    /** Greetings of two words or more: the second word follows the first. */
    private val GREETING_PHRASES: List<List<String>> = listOf(
        "good morning", "good evening", "good night", "good afternoon", "sabahınız xeyir", "sabahiniz xeyir",
        "sabahın xeyir", "sabahin xeyir", "axşamınız xeyir", "axsaminiz xeyir", "axşamın xeyir", "axsamin xeyir",
        "günortan xeyir", "gunortan xeyir", "günortanız xeyir", "gunortaniz xeyir", "gecəniz xeyrə", "geceniz xeyre",
        "iyi geceler", "iyi akşamlar", "iyi aksamlar", "iyi günler", "iyi gunler", "доброе утро", "добрый вечер",
        "добрый день", "доброго утра", "доброго дня", "спокойной ночи",
    ).map { it.split(' ') }

    /**
     * Whether [text] opens with a greeting ("hi", "hey Leonie", "good night all", "👋", "привет"):
     * never an acknowledgement, and never folded as "agrees" when two members say it.
     */
    fun startsWithGreeting(text: String): Boolean {
        val s = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace("\u0307", "")
        if (s.startsWith("👋")) return true
        val tokens = s.replace(Regex("[^\\p{L}\\p{N}\\s']"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
        return greetingAt(tokens, 0)
    }

    /**
     * Whether [text] opens like small talk: a greeting or a laugh ("Haha same, …"). Two members
     * saying that alike is chat, never a repeat to fold.
     */
    fun startsSocial(text: String): Boolean {
        if (startsWithGreeting(text)) return true
        val first = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ").split(Regex("\\s+")).firstOrNull { it.isNotEmpty() } ?: return false
        return LAUGHTER.matches(REPEAT.replace(first, "$1"))
    }

    private fun greetingAt(tokens: List<String>, index: Int): Boolean {
        val word = tokens.getOrNull(index) ?: return false
        if (GREETING.matches(word)) return true
        return GREETING_PHRASES.any { phrase -> phrase.indices.all { tokens.getOrNull(index + it) == phrase[it] } }
    }

    private val EMOTICONS = listOf(":-)", ":)", ":d", "xd", "<3", "))", ")")
    private val MENTION = Regex("@\\S+")
    private val DIGIT = Regex("\\d")
    private val LINK = Regex("(?i)https?://|www\\.")
    private val REPEAT = Regex("([^\\s])\\1{2,}")

    /** True when [text] says nothing a member should answer. */
    fun isAckOnly(
        text: String,
        hasAttachments: Boolean = false,
        rosterNames: Collection<String> = emptyList(),
        ownerName: String = "",
    ): Boolean {
        if (hasAttachments) return false
        val raw = text.trim()
        if (raw.isEmpty() || raw.length > MAX_LENGTH) return false
        if (raw.any { it == '?' || it == '？' || it == '؟' }) return false
        if (DIGIT.containsMatchIn(raw) || LINK.containsMatchIn(raw)) return false

        var s = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace("\u0307", "")
        val hadMention = MENTION.containsMatchIn(s)
        s = MENTION.replace(s, " ")
        (rosterNames + ownerName).map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
            .sortedByDescending { it.length }
            .forEach { name -> s = removeWord(s, name) }
        val (clusters, rest) = EmojiText.split(s)
        if (clusters.any { EmojiText.plain(it) !in ACK_EMOJI }) return false
        s = rest
        EMOTICONS.forEach { s = s.replace(it, " ") }
        s = s.replace(Regex("[.!,…~\\-*]"), " ")
        s = REPEAT.replace(s, "$1")
        val tokens = s.split(Regex("\\s+")).filter { it.isNotEmpty() }
        // Nothing left: an emoji or emoticon is an ack; a bare "@Rex" is a request.
        if (tokens.isEmpty()) return clusters.isNotEmpty() || !hadMention
        return matches(tokens)
    }

    /** [s] with every whole-word [word] replaced by a space. */
    private fun removeWord(s: String, word: String): String {
        val out = StringBuilder()
        var from = 0
        while (true) {
            val at = s.indexOf(word, from)
            if (at < 0) break
            val end = at + word.length
            val before = s.getOrNull(at - 1)
            val after = s.getOrNull(end)
            val whole = (before == null || !before.isLetterOrDigit()) && (after == null || !after.isLetterOrDigit())
            out.append(s, from, at).append(if (whole) " " else word)
            from = end
        }
        return out.append(s, from, s.length).toString()
    }

    /**
     * Greedy: at most [MAX_PHRASES] lexicon phrases (or laughs, or words for the whole group) must
     * use up every token. A word for the group only rides along a lexicon phrase: "thanks everyone"
     * is a thank-you, "guys!" or "hi everyone" calls them.
     */
    private fun matches(tokens: List<String>): Boolean {
        var index = 0
        var used = 0
        var phrases = 0
        var toGroup = false
        fun at(phrase: List<String>) = index + phrase.size <= tokens.size && phrase.indices.all { tokens[index + it] == phrase[it] }
        while (index < tokens.size) {
            if (used >= MAX_PHRASES) return false
            used++
            // A greeting is answered, never only acknowledged ("hi", "hey Leonie", "good night").
            if (greetingAt(tokens, index)) return false
            if (LAUGHTER.matches(tokens[index])) {
                index++
                continue
            }
            val phrase = PHRASES.firstOrNull(::at)
            if (phrase != null) {
                index += phrase.size
                phrases++
                continue
            }
            val group = GROUP.firstOrNull(::at) ?: return false
            index += group.size
            toGroup = true
        }
        return !toGroup || phrases > 0
    }

    /** Who a thank-you is for when it is the whole group ("thanks everyone", "thank you guys"). */
    private val GROUP: List<List<String>> = listOf(
        "everyone", "everybody", "guys", "folks", "all", "both", "you guys", "you all", "you both", "you two",
        "both of you", "all of you", "y'all", "yall",
        "всем", "ребята", "народ", "друзья", "uşaqlar", "usaqlar", "dostlar", "hamıya", "hamiya", "hamınıza", "haminiza",
        "herkese", "arkadaşlar", "arkadaslar",
    ).map { it.split(' ') }.sortedByDescending { it.size }

    private const val MAX_LENGTH = 60
    private const val MAX_PHRASES = 3
}
