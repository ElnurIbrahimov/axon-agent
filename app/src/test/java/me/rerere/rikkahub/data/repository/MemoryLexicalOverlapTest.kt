package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L06-1: the merge safety net's lexical overlap - used when a candidate row has no usable
 * vector, and by the in-batch batch-sibling check in MemoryOpsApplier.
 */
class MemoryLexicalOverlapTest {

    @Test fun `near-verbatim paraphrase scores at or above the merge threshold`() {
        val earlier = "User prefers dark mode in every app"
        val later = "User prefers dark mode in every app always"
        val score = memoryLexicalOverlap(earlier, later)
        assertTrue("score=$score", score >= MERGE_LEXICAL_THRESHOLD)
    }

    @Test fun `token reorder and case do not matter`() {
        val a = "Vim is the favourite editor for the user"
        val b = "user's favourite EDITOR is vim"
        assertTrue(memoryLexicalOverlap(a, b) >= MERGE_LEXICAL_THRESHOLD)
    }

    @Test fun `unrelated facts do not merge`() {
        val score = memoryLexicalOverlap("User lives in Baku", "User works in Berlin")
        assertTrue("score=$score", score < MERGE_LEXICAL_THRESHOLD)
    }

    @Test fun `a single shared token is not enough`() {
        assertEquals(0.0, memoryLexicalOverlap("User likes cats", "User likes dogs"), 0.0)
    }

    @Test fun `empty inputs score zero`() {
        assertEquals(0.0, memoryLexicalOverlap("", "User prefers dark mode"), 0.0)
        assertEquals(0.0, memoryLexicalOverlap("User prefers dark mode", "   "), 0.0)
    }

    @Test fun `Russian, Azerbaijani and Turkish function words are not search hits`() {
        assertEquals(listOf("нигяр"), memoryQueryTokens("что ты знаешь про Нигяр"))
        assertEquals(listOf("nigar"), memoryQueryTokens("Nigar haqqında nə bilirsən"))
        assertEquals(listOf("nigar"), memoryQueryTokens("Nigar hakkında ne biliyor musun"))
    }

    @Test fun `a name or a noun that is also a function word elsewhere is still a search hit`() {
        // "Ben" is a name, "su" is water in Azerbaijani and Turkish.
        assertEquals(listOf("ben"), memoryQueryTokens("What do you know about Ben?"))
        assertTrue("su" in memoryQueryTokens("su içdim"))
    }

    @Test fun `the merge safety net is wired into both extract paths`() {
        val repo = java.io.File(
            "src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(repo.contains("memoryLexicalOverlap(row.content, content)"))
        assertTrue(repo.contains("bestIsLexical"))
        val aux = java.io.File(
            "src/main/java/me/rerere/rikkahub/data/ai/memory/MemoryOpsApplier.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(aux.contains("batchSibling"))
        assertTrue(aux.contains("memoryLexicalOverlap(earlier, op.content)"))
    }
}
