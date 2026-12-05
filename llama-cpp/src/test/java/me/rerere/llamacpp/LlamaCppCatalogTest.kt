package me.rerere.llamacpp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integrity checks for the curated catalog. These are cheap invariants that would otherwise
 * only surface as a failed multi-gigabyte download or a broken-looking model picker.
 */
class LlamaCppCatalogTest {

    @Test
    fun `every entry points at a gguf file`() {
        LlamaCppCatalog.ENTRIES.forEach { entry ->
            assertTrue(
                "${entry.displayName}: file \"${entry.file}\" is not a .gguf file",
                entry.file.endsWith(".gguf"),
            )
        }
    }

    @Test
    fun `every entry has a non-zero size`() {
        LlamaCppCatalog.ENTRIES.forEach { entry ->
            assertTrue(
                "${entry.displayName} has a non-positive sizeBytes",
                entry.sizeBytes > 0L,
            )
        }
    }

    @Test
    fun `display names are unique`() {
        val names = LlamaCppCatalog.ENTRIES.map { it.displayName }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun `download urls are https resolve urls ending in gguf`() {
        LlamaCppCatalog.ENTRIES.forEach { entry ->
            val url = entry.resolveUrl()
            assertTrue(url, url.startsWith("https://huggingface.co/"))
            assertTrue(url, "/resolve/main/" in url)
            assertTrue(url, url.endsWith(".gguf"))
        }
    }

    @Test
    fun `every curated entry pins the vendor sha256`() {
        // Audit 2026-10-18 follow-up - HuggingFace LFS oids for the exact gguf files, so a
        // replaced upload fails verification instead of being silently trusted.
        LlamaCppCatalog.ENTRIES.forEach { entry ->
            val digest = entry.sha256
            assertTrue("${entry.displayName} has no curated sha256", digest != null)
            assertTrue(
                "${entry.displayName}: '$digest' is not a 64-char lowercase hex sha256",
                digest!!.length == 64 && digest.all { it in "0123456789abcdef" },
            )
        }
        assertEquals(
            "duplicate digests would mean a copy-paste error",
            LlamaCppCatalog.ENTRIES.size,
            LlamaCppCatalog.ENTRIES.mapNotNull { it.sha256 }.toSet().size,
        )
    }
}
