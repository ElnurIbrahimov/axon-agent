package me.rerere.locallm

import me.rerere.common.crypto.sha256Hex

import java.io.File
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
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

    /** The URL shape the llama.cpp catalog builds: a repo file at a full commit. */
    private val pinnedUrl =
        "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/cd0c74c575b5c416f3011b5b4c298077f26ca8c2/LFM3-1.7B-QAD-Q4_0.gguf"

    /** A GGUF magic header followed by [payloadSize] arbitrary bytes. */
    private fun ggufBytes(payloadSize: Int): ByteArray =
        byteArrayOf(0x47, 0x47, 0x55, 0x46) + ByteArray(payloadSize) { (it % 251).toByte() }

    /**
     * A server holding [content] that answers a Range request the way HuggingFace's resolve
     * endpoint does (206 and a Content-Range), recording each request's URL and Range header.
     */
    private fun rangeServer(content: ByteArray, requests: MutableList<Pair<String, String?>>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val request = chain.request()
                val range = request.header("Range")
                requests += request.url.toString() to range
                val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
                val type = "application/octet-stream".toMediaType()
                val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                if (from != null) {
                    val rest = content.copyOfRange(from, content.size)
                    builder.code(206).message("Partial Content")
                        .header("Content-Range", "bytes $from-${content.size - 1}/${content.size}")
                        .header("Content-Length", rest.size.toString())
                        .body(rest.toResponseBody(type))
                } else {
                    builder.code(200).message("OK")
                        .header("Content-Length", content.size.toString())
                        .body(content.toResponseBody(type))
                }
                builder.build()
            })
            .build()

    @Test
    fun `a commit-pinned resolve url installs as it is and may resume`() {
        assertEquals(pinnedUrl, ModelInstall.normalizeHuggingFaceUrl(pinnedUrl))
        assertTrue(ModelInstall.isValidDownloadUrl(pinnedUrl))
        assertTrue(isImmutableHuggingFaceResolveUrl(pinnedUrl))
        assertEquals(
            "the viewer link of the same commit becomes the same download",
            pinnedUrl,
            ModelInstall.normalizeHuggingFaceUrl(pinnedUrl.replace("/resolve/", "/blob/")),
        )
    }

    @Test
    fun `an interrupted download of a commit-pinned url resumes where it stopped`() {
        val content = ggufBytes(200_000)
        val stoppedAt = 70_000
        val dir = java.nio.file.Files.createTempDirectory("resume-pinned").toFile()
        try {
            val target = File(dir, "LFM3-1.7B-QAD-Q4_0.gguf")
            File(target.absolutePath + ".partial").writeBytes(content.copyOf(stoppedAt))
            val requests = mutableListOf<Pair<String, String?>>()

            // The whole file's digest: it only matches if the prefix already on disk is hashed too.
            val events = runBlocking {
                ModelInstall.download(rangeServer(content, requests), pinnedUrl, target, sha256Hex(content)).toList()
            }

            assertEquals("one request, for the rest of the file", listOf(pinnedUrl to "bytes=$stoppedAt-"), requests)
            assertTrue("expected Done, got ${events.last()}", events.last() is ModelInstall.Progress.Done)
            assertEquals(
                "progress starts where the partial ended",
                stoppedAt.toLong(),
                events.filterIsInstance<ModelInstall.Progress.Tick>().first().bytesRead,
            )
            assertArrayEquals("the resumed file is the whole file", content, target.readBytes())
            assertFalse(File(target.absolutePath + ".partial").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a partial download of a main url starts again instead of resuming`() {
        // The contrast that shows the commit is what allows the resume above: main may have
        // moved to another upload since the partial was written.
        val content = ggufBytes(200_000)
        val mainUrl = pinnedUrl.replace("cd0c74c575b5c416f3011b5b4c298077f26ca8c2", "main")
        val dir = java.nio.file.Files.createTempDirectory("resume-main").toFile()
        try {
            val target = File(dir, "LFM3-1.7B-QAD-Q4_0.gguf")
            File(target.absolutePath + ".partial").writeBytes(content.copyOf(70_000))
            val requests = mutableListOf<Pair<String, String?>>()

            val events = runBlocking {
                ModelInstall.download(rangeServer(content, requests), mainUrl, target, sha256Hex(content)).toList()
            }

            assertEquals("no Range for a mutable ref", listOf(mainUrl to null), requests)
            assertTrue("expected Done, got ${events.last()}", events.last() is ModelInstall.Progress.Done)
            assertArrayEquals(content, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }
}
