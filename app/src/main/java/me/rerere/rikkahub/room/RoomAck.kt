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

    /** One-word goodbyes, letters repeated or not ("bye", "byeee", "cya", "nite", "пока", "hələlik"). */
    private val GOODBYE = Regex(
        "^(?:b+y+e+|g+o+o+d+b+y+e+|c+y+a+|n+i+t+e+|n+n+|t+t+y+l+|l+a+t+e+r+|п+о+к+а+|h+ə+l+ə+l+i+k+|h+e+l+e+l+i+k+|" +
            "g+ö+r+ü+ş+ə+r+i+k+|g+o+r+u+s+e+r+i+k+|g+ö+r+ü+ş+ü+r+ü+z+|g+ö+r+ü+ş+ü+r+ü+k+|у+в+и+д+и+м+с+я+|б+ы+в+а+й+|" +
            "h+o+ş+ç+a+k+a+l+|h+o+s+c+a+k+a+l+)$",
    )

    private val GOODBYE_PHRASES: List<List<String>> = listOf(
        "bye bye", "see you", "see ya", "talk later", "sleep well", "sweet dreams", "до свидания", "до завтра",
        "до встречи", "до скорого", "доброй ночи", "сладких снов", "gecən xeyrə", "gecen xeyre", "sabaha qədər",
        "görüşmək üzrə", "gorusmek uzre", "şirin yuxular", "sirin yuxular", "iyi uykular", "hoşça kal", "hosca kal",
        "hoşça kalın", "tatlı rüyalar", "tatli ruyalar",
    ).map { it.split(' ') }

    private fun goodbyeAt(tokens: List<String>, index: Int): Boolean {
        val word = tokens.getOrNull(index) ?: return false
        if (GOODBYE.matches(word)) return true
        return GOODBYE_PHRASES.any { phrase -> phrase.indices.all { tokens.getOrNull(index + it) == phrase[it] } }
    }

    /**
     * N4: a hello or a goodbye to the room ("hey", "hi all", "hey how are you?", "good night all",
     * "bye!", "see ya", "👋", "привет"): in a chat room everyone says something back, and nobody is
     * offered PASS. It must open with one, after at most [MAX_LEAD_INS] lead-ins ("ok good night",
     * "thanks, bye"). "night", "morning", "evening" and "later" count only as the whole message, at
     * most [SOFT_WORDS] words with a word for the group ("night all", "morning!", "ok later"), and
     * never with a "?" anywhere: "last night was rough", "this morning I…", "later tonight?" and
     * "and later?" are ordinary messages, and so is a longer one that only opens with a hello.
     * "пока" and "hələlik" also mean "for now": they count only with nothing but words for the group,
     * another goodbye, a goodnight or a thank-you after them, never with a "?" ("Спасибо, пока" and
     * "Пока, спасибо!" are one, "пока не знаю" and "пока хорошо" are not).
     */
    fun isGreeting(text: String): Boolean {
        val s = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace("\u0307", "")
        val found = TOKEN.findAll(s).toList()
        val tokens = found.map { it.value }
        if (tokens.size > GREETING_WORDS) return false
        if (s.startsWith("👋")) return true
        val at = openingAt(tokens) { i ->
            s.substring(found[i].range.last + 1).trimStart().firstOrNull()?.let { it in CALL_MARKS } == true
        }
        val word = tokens.getOrNull(at) ?: return false
        if (collapsed(word) in SOFT_GREETINGS) {
            if (QUESTION.containsMatchIn(text)) return false
            return tokens.size - at <= SOFT_WORDS && tokens.drop(at + 1).all { it in TO_GROUP }
        }
        if (collapsed(word) in FOR_NOW_GOODBYES) {
            if (QUESTION.containsMatchIn(text)) return false
            return onlyGroupOrGoodbye(tokens, at + 1)
        }
        return greetingAt(tokens, at) || goodbyeAt(tokens, at)
    }

    /** Goodbyes that also mean "for now" ("пока не знаю", "hələlik gözləyək"). */
    private val FOR_NOW_GOODBYES = setOf("пока", "hələlik", "helelik")

    /**
     * Whether every word from [from] on is a word for the group, a goodbye, a goodnight or a
     * thank-you ("всем", "до завтра", "спокойной ночи", "спасибо"); never "ok" or "хорошо"
     * ("пока хорошо" is "so far so good").
     */
    private fun onlyGroupOrGoodbye(tokens: List<String>, from: Int): Boolean {
        var at = from
        while (at < tokens.size) {
            if (tokens[at] in TO_GROUP || GOODBYE.matches(tokens[at]) || GREETING.matches(tokens[at])) {
                at++
                continue
            }
            val phrase = AFTER_FOR_NOW.firstOrNull { p -> p.indices.all { tokens.getOrNull(at + it) == p[it] } } ?: return false
            at += phrase.size
        }
        return true
    }

    /**
     * Past at most [MAX_LEAD_INS] lead-in phrases ("ok", "thank you", "ладно") and one word for the
     * group before, between or after them ("Всем спасибо, пока", "Thanks all, good night").
     * [calledOut]: a "," or "!" follows the word at that index ("Thanks all, night!").
     */
    private fun openingAt(tokens: List<String>, calledOut: (Int) -> Boolean): Int {
        var at = 0
        var leadIns = 0
        var group = false
        while (true) {
            val phrase = if (leadIns < MAX_LEAD_INS) {
                LEAD_IN_PHRASES.firstOrNull { p -> p.indices.all { tokens.getOrNull(at + it) == p[it] } }
            } else {
                null
            }
            if (phrase != null) {
                at += phrase.size
                leadIns++
                continue
            }
            val word = tokens.getOrNull(at)
            // "all" says how long ("all night", "Well, all morning.") unless a "," or "!" calls them
            // out ("Thanks all, night!"): with none, it is the group only after a lead-in and never
            // right before night/morning/evening/later.
            val allIsHowLong = word == "all" && !calledOut(at) &&
                (leadIns == 0 || tokens.getOrNull(at + 1)?.let { collapsed(it) in SOFT_GREETINGS } == true)
            if (group || word == null || word !in GROUP_FIRST || allIsHowLong) break
            at++
            group = true
        }
        return at
    }

    private val QUESTION = Regex("[?？؟]")

    /** A word: letters, digits and apostrophes ("y'all"); anything else separates words. */
    private val TOKEN = Regex("[\\p{L}\\p{N}']+")

    private val CALL_MARKS = setOf(',', '!', '，', '！')

    /** Thank-yous: a lead-in, and after "пока"/"hələlik" still part of the goodbye ("Пока, спасибо!"). */
    private val THANKS: List<String> = listOf(
        "thanks", "thank you", "thx", "ty",
        "спасибо", "спасибо большое", "спс",
        "sağ ol", "sağol", "sag ol", "sagol", "sağ olun", "sağolun", "sag olun", "çox sağ ol", "çox sağol", "cox sag ol",
        "cox sagol", "təşəkkürlər", "tesekkurler",
        "teşekkürler", "teşekkür ederim", "tesekkur ederim", "tşk", "tsk",
    )

    /**
     * What may come before a hello or goodbye. Not "and": "and later?" goes on with what was said.
     * "so" may ("So, good night everyone"): a soft word after it still needs no "?" ("so later tonight?").
     */
    private val LEAD_IN_PHRASES: List<List<String>> = (
        listOf(
            "ok", "okay", "okey", "k", "alright", "all right", "well", "anyway", "anyways", "oh", "ah", "cool", "so",
            // Russian
            "ладно", "ну", "всё", "все", "ок", "окей", "хорошо", "короче",
            // Azerbaijani, with and without its letters
            "oldu", "yaxşı", "yaxsi", "tamam",
            // Turkish
            "peki", "tamamdır", "hadi", "neyse", "eyvallah",
        ) + THANKS
    ).map { it.split(' ') }.distinct().sortedByDescending { it.size }

    /** What may follow "пока"/"hələlik" in a goodbye besides group words and one-word goodbyes or hellos. */
    private val AFTER_FOR_NOW: List<List<String>> =
        (GOODBYE_PHRASES + GREETING_PHRASES + THANKS.map { it.split(' ') }).distinct().sortedByDescending { it.size }

    /** A word for the group before the hello or goodbye ("Всем привет", "Hamıya salam", "Ребята, пока"). */
    private val GROUP_FIRST = setOf(
        "всем", "hamıya", "hamiya", "hamınıza", "haminiza", "herkese", "everyone", "everybody", "guys", "all",
        "ребята", "народ", "друзья", "uşaqlar", "usaqlar", "dostlar", "arkadaşlar", "arkadaslar",
    )

    /** At most this many lead-in phrases before the hello or goodbye. */
    private const val MAX_LEAD_INS = 2

    /** [word] with each run of one letter as one ("niiight" -> "night", "nn" -> "n"). */
    private fun collapsed(word: String): String = buildString { word.forEach { c -> if (isEmpty() || last() != c) append(c) } }

    /** Words that are a hello or goodbye only as the whole message ("night!", "morning all", "later!"). */
    private val SOFT_GREETINGS = setOf("night", "nite", "morning", "evening", "later", "n")

    /** What may follow a soft greeting: a word for the group. */
    private val TO_GROUP = setOf(
        "all", "everyone", "everybody", "guys", "folks", "y'all", "yall", "you", "both", "two", "peeps", "people", "fam",
        "gang", "всем", "все", "ребята", "народ", "друзья", "hamıya", "hamiya", "hamınıza", "haminiza", "hamı", "uşaqlar",
        "usaqlar", "dostlar", "herkese", "herkes", "arkadaşlar", "arkadaslar",
    )

    /** A soft greeting with more words than this is an ordinary message. */
    private const val SOFT_WORDS = 3

    /** A greeting or goodbye longer than this many words is an ordinary message that opens with one. */
    private const val GREETING_WORDS = 6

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
