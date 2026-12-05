package me.rerere.rikkahub.data.ai.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L04-11 - the extraction prompt's rules were the only filter. The extraction
 * model is the fast one by default, so a model that ignored them wrote a question, its own voice,
 * or a verbatim credential into a store that is embedded, ranked, injected and backed up.
 */
class MemoryContentGuardTest {

    @Test
    fun `ordinary facts are storable`() {
        for (t in listOf(
            "User lives in Baku with their sister.",
            "Prefers dark mode in every editor.",
            "Uses Kotlin and Compose for Android work.",
            "Allergic to peanuts.",
            "Project deadline is 15 March.",
        )) {
            assertTrue("expected storable: $t", isStorableMemoryContent(t))
        }
    }

    @Test
    fun `a question is not a durable fact`() {
        assertFalse(isStorableMemoryContent("What is your name?"))
        assertFalse(isStorableMemoryContent("Can you remind me tomorrow?"))
    }

    @Test
    fun `the assistant's own voice is rejected`() {
        assertFalse(isStorableMemoryContent("Assistant: I will remember that."))
        assertFalse(isStorableMemoryContent("AI: noted, the user likes tea."))
        assertFalse(isStorableMemoryContent("Bot: hello there, how can I help"))
    }

    @Test
    fun `verbatim credentials are rejected`() {
        assertFalse("openai key", isStorableMemoryContent("Key is sk-proj-abcdefgh12345678"))
        assertFalse("aws key", isStorableMemoryContent("AWS AKIAIOSFODNN7EXAMPLE here"))
        assertFalse("github token", isStorableMemoryContent("token ghp_abcdefghijklmnop1234"))
        assertFalse("bearer", isStorableMemoryContent("Header Bearer abcdefghij.klmnop"))
        assertFalse("jwt", isStorableMemoryContent("JWT eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NSJ9.sig"))
    }

    @Test
    fun `a card-like digit run is rejected`() {
        assertFalse(isStorableMemoryContent("Card 4111111111111111 on file"))
    }

    @Test
    fun `a long unbroken run is rejected`() {
        assertFalse(isStorableMemoryContent("secret abcdefghijklmnopqrstuvwxyz0123456789"))
    }

    @Test
    fun `the parser applies the guard to both contracts`() {
        val ops = parseExtractionOps(
            """{"ops":[{"op":"add","content":"What is your name?"},
                {"op":"add","content":"User lives in Baku."}]}""",
        )
        assertEquals(1, ops.size)
        assertTrue(ops.first() is MemoryOp.Add)
        assertTrue((ops.first() as MemoryOp.Add).content.contains("Baku"))

        val legacy = parseExtractedMemories(
            """{"memories":[{"content":"Assistant: I will remember this."},{"content":"Likes green tea."}]}""",
        )
        assertEquals(1, legacy.size)
        assertTrue(legacy.first().contains("green tea"))
    }
}
