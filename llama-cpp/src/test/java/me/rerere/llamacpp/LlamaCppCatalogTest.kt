package me.rerere.llamacpp

import me.rerere.locallm.ModelInstall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integrity checks for the curated catalog. These are cheap invariants that would otherwise
 * only surface as a failed multi-gigabyte download or a broken-looking model picker.
 */
class LlamaCppCatalogTest {

    private data class Pin(
        val repo: String,
        val revision: String,
        val file: String,
        val sizeBytes: Long,
        val sha256: String?,
    )

    /** Each file as the HuggingFace API reported it at its commit (size and LFS SHA-256). */
    private val pinned = listOf(
        Pin(
            "LiquidAI/LFM3-1.7B-GGUF",
            "cd0c74c575b5c416f3011b5b4c298077f26ca8c2",
            "LFM3-1.7B-QAD-Q4_0.gguf",
            1_049_615_680L,
            "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
        ),
        Pin(
            "bartowski/Spark-X2.6-4B-GGUF",
            "17682e38297a4510899b12a95ab3d8dcebc674e5",
            "Spark-X2.6-4B-Q4_0.gguf",
            2_412_137_088L,
            "11cb688da063865c23bf8e0a40e2ad1e30af26ba5545e8e3c4d48367a76edc26",
        ),
        Pin(
            "Nanbeige/Nanbeige4.3-3B-GGUF",
            "fe50591c889c2beeb957f0bc39a9bec23783846f",
            "Nanbeige4.3-3B-Q4_K_M.gguf",
            2_793_675_360L,
            "13e6af49c47760a4f05cb438ca6d0828ff351f937e9f3fd78ae87a54b23c67d8",
        ),
    )

    @Test
    fun `the catalog is exactly the three pinned files`() {
        // An entry added, dropped or edited here without being checked against the live API
        // (tools/check-model-catalog.mjs) fails this, not a user's first download.
        assertEquals(
            pinned,
            LlamaCppCatalog.ENTRIES.map { Pin(it.repo, it.revision, it.file, it.sizeBytes, it.sha256) },
        )
    }

    @Test
    fun `every revision is a whole commit hash`() {
        // A branch name or a short hash can point somewhere else tomorrow; only a full commit
        // keeps the pinned size and digest true and lets an interrupted download resume.
        LlamaCppCatalog.ENTRIES.forEach { entry ->
            assertTrue(
                "${entry.displayName}: '${entry.revision}' is not a 40-char lowercase hex commit",
                entry.revision.length == 40 && entry.revision.all { it in "0123456789abcdef" },
            )
        }
    }

    @Test
    fun `entries are ordered smallest first`() {
        // The default download is the first entry, which must be the one the most phones hold.
        val sizes = LlamaCppCatalog.ENTRIES.map { it.sizeBytes }
        assertEquals(sizes.sorted(), sizes)
        val floors = LlamaCppCatalog.ENTRIES.map { it.minMemGb }
        assertEquals("a bigger file never needs less RAM", floors.sorted(), floors)
    }

    @Test
    fun `download urls point at the pinned commit and install as they are`() {
        LlamaCppCatalog.ENTRIES.forEach { entry ->
            val url = entry.resolveUrl()
            assertEquals("https://huggingface.co/${entry.repo}/resolve/${entry.revision}/${entry.file}", url)
            // The URL reaches the downloader unchanged and passes its check, so the commit in it
            // is what decides whether a partial download may resume.
            assertEquals(url, ModelInstall.normalizeHuggingFaceUrl(url))
            assertTrue(url, ModelInstall.isValidDownloadUrl(url))
            assertEquals(entry.file, ModelInstall.extractFileNameFromUrl(url))
        }
    }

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
    fun `display names are unique`() {
        val names = LlamaCppCatalog.ENTRIES.map { it.displayName }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun `every curated entry pins the vendor sha256`() {
        // HuggingFace LFS oids for the exact gguf files, so a replaced upload fails verification
        // instead of being silently trusted.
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

    @Test
    fun `every entry can think and call tools and names its languages`() {
        // Read from each file's own chat template; the androidTest checks the tags against the
        // template the runtime renders.
        LlamaCppCatalog.ENTRIES.forEach { entry ->
            assertEquals(entry.displayName, listOf("thinking", "tools"), entry.tags)
            assertTrue("${entry.displayName} names no language", entry.languages.isNotEmpty())
        }
    }
}
