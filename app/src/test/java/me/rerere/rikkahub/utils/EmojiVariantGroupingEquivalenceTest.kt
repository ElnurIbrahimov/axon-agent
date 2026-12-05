package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C31 (L19) - the single-pass grouping must be OUTPUT-IDENTICAL to the pairwise
 * algorithm it replaces (first-occurrence group order, tone ordering, exact-duplicate
 * skipping, empty-base singletons). The old algorithm is re-implemented here verbatim as
 * the oracle.
 */
class EmojiVariantGroupingEquivalenceTest {

    private fun e(name: String, vararg code: String) = Emoji(name = name, emoji = name, code = code.toList())

    /** The pre-C31 pairwise algorithm, verbatim. */
    private fun oldGroup(emojis: List<Emoji>): Map<Emoji, List<Emoji>> {
        val skinToneModifiers = setOf("1F3FB", "1F3FC", "1F3FD", "1F3FE", "1F3FF")
        fun areVariants(a: Emoji, b: Emoji): Boolean {
            val baseA = a.code.filter { it !in skinToneModifiers }
            val baseB = b.code.filter { it !in skinToneModifiers }
            return baseA == baseB && baseA.isNotEmpty()
        }
        val grouped = mutableMapOf<Emoji, MutableList<Emoji>>()
        val processed = mutableSetOf<Emoji>()
        for (emoji in emojis) {
            if (emoji in processed) continue
            val variants = mutableListOf(emoji)
            for (other in emojis) {
                if (other != emoji && areVariants(emoji, other)) {
                    variants.add(other)
                    processed.add(other)
                }
            }
            variants.sortBy { v ->
                val order = listOf("1F3FB", "1F3FC", "1F3FD", "1F3FE", "1F3FF")
                val tone = v.code.find { it in order }
                tone?.let { order.indexOf(it) } ?: -1
            }
            grouped[variants.first()] = variants
            processed.add(emoji)
        }
        return grouped
    }

    private fun assertEquivalent(emojis: List<Emoji>) {
        val old = oldGroup(emojis)
        val new = EmojiUtils.groupEmojisByVariants(emojis)
        assertEquals("keys order", old.keys.toList(), new.keys.toList())
        for (key in old.keys) {
            assertEquals("variants for $key", old.getValue(key), new.getValue(key))
        }
    }

    @Test
    fun `tone variants, doubles and unrelated entries group identically`() {
        assertEquivalent(
            listOf(
                e("wave", "1F44B"),
                e("wave-med", "1F44B", "1F3FD"),
                e("wave-dark", "1F44B", "1F3FF"),
                e("cat", "1F408"),
                e("wave-light", "1F44B", "1F3FB"),
                e("cat2", "1F408"),          // exact duplicate -> skipped old and new
                e("triangle", "1F6D0"),
                e("tri-skinned", "1F6D0", "1F3FE"),
            ),
        )
    }

    @Test
    fun `multi-codepoint bases group identically`() {
        assertEquivalent(
            listOf(
                e("family", "1F468", "200D", "1F469", "200D", "1F467"),
                e("family-med", "1F468", "1F3FD", "200D", "1F469", "1F3FD", "200D", "1F467", "1F3FD"),
                e("flag", "1F1E6", "1F1E7"),
            ),
        )
    }

    @Test
    fun `bare skin-tone sequences stay singletons`() {
        assertEquivalent(
            listOf(
                e("tone-only", "1F3FB"),
                e("tone-only-2", "1F3FD"),
                e("real", "1F44D"),
            ),
        )
    }

    @Test
    fun `group order is first occurrence regardless of interleaving`() {
        val out = EmojiUtils.groupEmojisByVariants(
            listOf(
                e("b1", "1F600"),
                e("a1", "1F601"),
                e("b2", "1F600", "1F3FB"),
                e("a2", "1F601", "1F3FB"),
            ),
        )
        assertEquals(listOf("b1", "a1"), out.keys.map { it.name })
        // tone-less variant first inside each group
        assertTrue(out.values.all { it.first().code.size == 1 })
    }
}
