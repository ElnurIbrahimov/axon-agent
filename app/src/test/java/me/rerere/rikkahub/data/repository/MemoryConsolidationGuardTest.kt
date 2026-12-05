package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D5-F1 - `consolidateDuplicates` merged memories on embedding cosine alone and
 * deleted the loser. Facts with the same shape ("X's birthday is March 3") embed close
 * together but are not the same fact. A merge now also needs lexical subject overlap.
 *
 * These fixtures are the ones that matter: distinct relations must never merge, near
 * duplicates still should, and a paraphrase with different words is allowed to stay separate
 * (keeping two rows is noise; merging two facts is data loss).
 */
class MemoryConsolidationGuardTest {

    @Test
    fun `distinct relations with the same shape do not merge`() {
        assertFalse(
            memoryContentsShareSubject(
                "wife's birthday is March 3",
                "daughter's birthday is March 3",
            ),
        )
        assertFalse(
            memoryContentsShareSubject(
                "my brother lives in Berlin",
                "my sister lives in Berlin",
            ),
        )
    }

    @Test
    fun `a fact about another person is not a richer version of the owner's fact`() {
        // The review's case: the subset rule called these the same subject, the daily pass
        // deleted the shorter one and the owner lost "lives in Baku".
        assertFalse(memoryContentsShareSubject("User lives in Baku", "User's sister lives in Baku"))
        assertFalse(memoryContentsShareSubject("User works at Azercell", "User's colleague works at Azercell"))
        assertFalse(memoryContentsShareSubject("Живёт в Баку", "Сестра живёт в Баку"))
        assertFalse(memoryContentsShareSubject("Bakıda yaşayır", "Bacısı Bakıda yaşayır"))
    }

    @Test
    fun `a preference flip does not merge`() {
        assertFalse(memoryContentsShareSubject("prefers dark mode", "prefers light mode"))
    }

    @Test
    fun `a richer restatement of the same fact merges`() {
        assertTrue(
            memoryContentsShareSubject(
                "User loves coffee",
                "User really loves coffee and drinks it every morning",
            ),
        )
    }

    @Test
    fun `near duplicates still merge`() {
        assertTrue(memoryContentsShareSubject("lives in Baku", "lives in Baku, Azerbaijan"))
        assertTrue(
            memoryContentsShareSubject(
                "works at Whitfield Quantum as an engineer",
                "works at Whitfield Quantum as an engineer.",
            ),
        )
    }

    @Test
    fun `an exact duplicate merges`() {
        assertTrue(memoryContentsShareSubject("allergic to peanuts", "allergic to peanuts"))
    }

    @Test
    fun `empty or stopword-only content never merges`() {
        assertFalse(memoryContentsShareSubject("", "allergic to peanuts"))
        assertFalse(memoryContentsShareSubject("the a an", "the a an"))
    }
}
