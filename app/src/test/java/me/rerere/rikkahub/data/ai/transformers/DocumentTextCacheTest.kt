package me.rerere.rikkahub.data.ai.transformers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A document's text is read once per file version and never sent whole when huge. */
class DocumentTextCacheTest {

    @Test
    fun `long text is cut with a note saying how much was left out`() {
        val capped = capDocumentText("a".repeat(MAX_DOCUMENT_TEXT_CHARS + 50))
        assertTrue(capped.startsWith("a".repeat(MAX_DOCUMENT_TEXT_CHARS)))
        assertFalse(capped.startsWith("a".repeat(MAX_DOCUMENT_TEXT_CHARS + 1)))
        assertTrue(capped.contains("50 more characters"))
        assertEquals("short", capDocumentText("short"))
    }

    @Test
    fun `the cache key follows the file version`() {
        val key = documentCacheKey("/x/doc.pdf", 10, 1_000, "application/pdf")
        assertEquals(key, documentCacheKey("/x/doc.pdf", 10, 1_000, "application/pdf"))
        assertNotEquals(key, documentCacheKey("/x/doc.pdf", 10, 2_000, "application/pdf"))
        assertNotEquals(key, documentCacheKey("/x/doc.pdf", 11, 1_000, "application/pdf"))
        assertNotEquals(key, documentCacheKey("/y/doc.pdf", 10, 1_000, "application/pdf"))
        assertTrue("a safe file name", key.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `a big plain file is read only up to the limit`() {
        val file = java.io.File.createTempFile("big", ".txt").apply {
            writeText("x".repeat(5_000))
            deleteOnExit()
        }
        val head = readHead(file, 1_024)
        assertTrue(head.startsWith("x".repeat(1_024)))
        assertFalse(head.startsWith("x".repeat(1_025)))
        assertTrue(head.contains("[truncated"))
    }
}
