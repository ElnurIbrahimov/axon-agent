package me.rerere.rikkahub.data.ai.memory

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 06-P2 - a vector computed for captured text must only be stored while the row
 * still carries that text (the row may be edited or deleted while the embedding call is
 * in flight). Pins the pure guard and its wiring in both embedding write paths.
 */
class MemoryEmbeddingGuardTest {

    @Test
    fun `a vector is stored only while the row still matches the captured text`() {
        assertTrue(shouldStoreEmbedding(current = "note A", captured = "note A"))
        assertFalse(shouldStoreEmbedding(current = "note B", captured = "note A"))
        assertFalse(shouldStoreEmbedding(current = null, captured = "note A"))
    }

    @Test
    fun `both embedding write paths consult the guard`() {
        val src = File("src/main/java/me/rerere/rikkahub/data/ai/memory/MemoryEmbeddingService.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "embedAndStore must re-check the row before storing",
            src.contains("if (!shouldStoreEmbedding(current?.content, content))"),
        )
        assertTrue(
            "backfill must re-check each row before storing",
            src.contains("if (!shouldStoreEmbedding(current?.content, row.content))"),
        )
    }
}
