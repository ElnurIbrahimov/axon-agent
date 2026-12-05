package me.rerere.rikkahub.room

/**
 * How the rooms name him: his nickname when he set one, else the name his assistants' "About the
 * user" profile already uses for him. Never "Owner": with no name known, the rooms label him
 * [UNNAMED] (what `{{user}}` gives too) and tell each member to just call him "you".
 */
object RoomOwnerName {
    /** His label in `<msg from="…">` and the prompts when no name is known. */
    const val UNNAMED = "User"

    /** [nickname] when set, else the first name a profile in [profiles] gives; "" when neither. */
    fun resolve(nickname: String, profiles: List<String?>): String {
        nickname.trim().takeIf { it.isNotEmpty() }?.let { return it.take(MAX_NAME) }
        return profiles.firstNotNullOfOrNull { profile -> profile?.let(::fromProfile) }.orEmpty()
    }

    /** How room text names him: [name], or [UNNAMED]. */
    fun label(name: String): String = name.trim().ifBlank { UNNAMED }

    /** No name is known: the rules ask members to call him "you". */
    fun unnamed(label: String): Boolean = label.isBlank() || label == UNNAMED

    /**
     * The first name a third-person profile gives him ("Sam is a researcher…", "Name: Sam",
     * "The user, Sam, …", "The user's name is Sam …"); null when it names nobody.
     */
    fun fromProfile(profile: String): String? {
        val text = profile.trim()
        if (text.isEmpty()) return null
        EXPLICIT.forEach { pattern -> pattern.find(text)?.let { match -> clean(match.groupValues[1])?.let { return it } } }
        val lead = LEADING.find(text) ?: return null
        return clean(lead.groupValues[1])
    }

    private fun clean(word: String): String? =
        word.trim().trimEnd('\'', '’', '-').takeIf { it.length >= 2 && it.lowercase() !in NOT_NAMES }

    private const val NAME = "(\\p{Lu}[\\p{L}'’-]{1,29})"

    private val EXPLICIT = listOf(
        // "Name: Sam", "The user's name is Sam", "goes by Sam"
        Regex("(?<![\\p{L}])[Nn]ame\\s*(?::|-|–|—|\\bis\\b)\\s*$NAME"),
        Regex("\\bgoes by\\s+$NAME"),
        // "The user, Sam, …", "The user (Sam) …"
        Regex("\\b[Tt]he user\\s*[,(]\\s*$NAME"),
    )

    // A profile that opens with his name: "Sam is …", "Sam Hale, a …", "Sam (…) …".
    private val LEADING = Regex("^$NAME(?:\\s+[\\p{Lu}][\\p{L}'’-]+)?\\s*(?:,|\\(|—|–|'s\\b|’s\\b|\\s(?:is|was|lives|works|has|prefers|speaks|uses|likes|wants|builds)\\b)")

    // Capitalised words a profile opens with that are not a name.
    private val NOT_NAMES = setOf(
        "the", "this", "that", "user", "owner", "he", "she", "they", "his", "her", "their", "a", "an", "name",
        "lives", "works", "based", "prefers", "speaks", "uses", "likes", "wants", "currently", "male", "female",
        "age", "person", "profile", "about", "mr", "ms", "mrs", "dr", "it", "someone", "one",
    )

    private const val MAX_NAME = 40
}
