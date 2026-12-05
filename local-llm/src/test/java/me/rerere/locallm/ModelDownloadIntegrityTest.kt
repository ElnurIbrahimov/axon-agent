package me.rerere.locallm

import me.rerere.common.crypto.sha256Hex

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.2.3 - download integrity: immutable-ref resume guard, free-space
 * precheck, streaming SHA-256 verification (catalog checksum), and delete-partial on
 * integrity failure.
 */
class ModelDownloadIntegrityTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `only commit-pinned resolve urls are resumable`() {
        assertTrue(
            isImmutableHuggingFaceResolveUrl(
                "https://huggingface.co/owner/repo/resolve/0123456789abcdef0123456789abcdef01234567/model.gguf",
            ),
        )
        assertTrue(isImmutableHuggingFaceResolveUrl("https://huggingface.co/o/r/resolve/abc1234/model.gguf"))
        assertFalse("main is mutable", isImmutableHuggingFaceResolveUrl("https://huggingface.co/o/r/resolve/main/model.gguf"))
        assertFalse("a branch name is mutable", isImmutableHuggingFaceResolveUrl("https://huggingface.co/o/r/resolve/dev2/model.gguf"))
        assertFalse("sha too short", isImmutableHuggingFaceResolveUrl("https://huggingface.co/o/r/resolve/abc12/model.gguf"))
        assertFalse("no resolve marker", isImmutableHuggingFaceResolveUrl("https://example.com/model.gguf"))
    }

    @Test
    fun `free space precheck keeps a reserve margin`() {
        val needed = 1_000_000_000L
        assertTrue(hasSufficientFreeSpace(needed + FREE_SPACE_RESERVE_BYTES, needed))
        assertTrue(hasSufficientFreeSpace(needed + FREE_SPACE_RESERVE_BYTES + 1, needed))
        assertFalse(hasSufficientFreeSpace(needed, needed))
        assertFalse(hasSufficientFreeSpace(needed + FREE_SPACE_RESERVE_BYTES - 1, needed))
        assertTrue("negative needs are treated as zero", hasSufficientFreeSpace(FREE_SPACE_RESERVE_BYTES, -100))
    }

    @Test
    fun `sha256 helper matches known vectors`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc".toByteArray()),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(ByteArray(0)),
        )
    }

    @Test
    fun `checksums are normalized and malformed values disable verification`() {
        val valid = "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"
        assertEquals(valid.lowercase(), normalizeSha256(valid))
        assertEquals(valid.lowercase(), normalizeSha256("  $valid  "))
        assertNull(normalizeSha256(null))
        assertNull(normalizeSha256(""))
        assertNull(normalizeSha256("not-a-hash"))
        assertNull(normalizeSha256("abc123"))
        assertNull("non-hex characters are rejected", normalizeSha256("z".repeat(64)))
    }

    @Test
    fun `trust-on-first-use digest sidecar round-trips and rejects malformed pins`() {
        val dir = java.nio.file.Files.createTempDirectory("tofu-digest").toFile()
        try {
            val target = File(dir, "model.gguf")
            assertNull("no pin before the first install", readPinnedDigest(target))
            val hex = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            assertTrue(writePinnedDigest(target, hex.uppercase()))
            assertEquals(hex, readPinnedDigest(target))
            assertTrue(digestSidecarFor(target).isFile)

            // A malformed sidecar (torn write, user edit) disables verification instead of
            // matching arbitrary bytes.
            digestSidecarFor(target).writeText("not-a-digest")
            assertNull(readPinnedDigest(target))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the TOFU mismatch path names the pin and deletes the partial`() {
        val source = repoFile("local-llm/src/main/java/me/rerere/locallm/ModelInstall.kt").readText()
        val download = source.substringAfter("fun download(").substringBefore("fun copyFromStream(")
        assertTrue(download.contains("digest pinned on first install"))
        assertTrue(
            "verification runs against the effective digest",
            download.contains("if (effectiveExpectedDigest != null && actual != effectiveExpectedDigest)"),
        )
        val mismatchBlock = download.substringAfter("SHA-256 mismatch").substringBefore("if (target.exists())")
        assertTrue("partial is deleted on mismatch", mismatchBlock.contains("partial.delete()"))
    }

    @Test
    fun `download wires the resume guard, free-space check and checksum verification`() {
        val source = repoFile("local-llm/src/main/java/me/rerere/locallm/ModelInstall.kt").readText()
        val download = source.substringAfter("fun download(").substringBefore("fun copyFromStream(")
        assertTrue("resume guard exists", download.contains("isImmutableHuggingFaceResolveUrl(normalized)"))
        assertTrue("mutable-ref partial is discarded", download.contains("Discarding \$resumeFromCandidate-byte partial"))
        assertTrue("free-space precheck exists", download.contains("hasSufficientFreeSpace(usable, needed)"))
        assertTrue("checksum is streamed", download.contains("digest.update(buf, 0, n)"))
        assertTrue("resumed prefix is hashed", download.contains("updateDigestFromFile(partial, digest)"))
        assertTrue("mismatch deletes the partial", download.contains("SHA-256 mismatch"))
        assertTrue(
            "vendor checksum wins, TOFU pin is the fallback",
            download.contains("val pinnedDigest = if (expectedDigest == null) readPinnedDigest(target) else null"),
        )
        assertTrue("uncurated install pins its digest", download.contains("writePinnedDigest(target, actual)"))
        val mismatchBlock = download.substringAfter("SHA-256 mismatch").substringBefore("if (target.exists())")
        assertTrue("delete happens before failing", mismatchBlock.contains("partial.delete()"))
        assertTrue(
            "a checksum-mismatch failure is a clear message, not a crash",
            download.contains("failed its SHA-256 checksum"),
        )
    }

    @Test
    fun `catalog entries can carry a checksum and install paths pass it through`() {
        val liteRtCatalog = repoFile("local-llm/src/main/java/me/rerere/locallm/litert/LiteRtCatalog.kt").readText()
        assertTrue(liteRtCatalog.contains("val sha256: String? = null"))
        val llamaCatalog = repoFile("llama-cpp/src/main/java/me/rerere/llamacpp/LlamaCppCatalog.kt").readText()
        assertTrue(llamaCatalog.contains("val sha256: String? = null"))
        val viewModel = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/locallm/SettingLocalLlmViewModel.kt",
        ).readText()
        assertTrue(viewModel.contains("fun startManualDownload(url: String, expectedSha256: String? = null)"))
        assertTrue(viewModel.contains("ModelInstall.download(httpClient, url, target, expectedSha256)"))
        val ui = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/components/ProviderConfigure.kt",
        ).readText()
        assertEquals(
            "both catalog cards pass their checksum",
            2,
            Regex("startManualDownload\\(entry\\.resolveUrl\\(\\), entry\\.sha256\\)").findAll(ui).count(),
        )
    }
}
