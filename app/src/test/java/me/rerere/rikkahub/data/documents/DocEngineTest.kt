package me.rerere.rikkahub.data.documents

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Base64

/**
 * D5: the offline document engine. Kotlin picks the file's name, folder and extension; the page
 * has no network (CSP, a 403 interceptor, no inline script); the bridge is capped at 25 MB; and
 * pictures come only from this chat's files and the Axon folders.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DocEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun fileNameSanitizedNoTraversal() {
        val cases = listOf(
            "../../data/data/me.rerere.rikkahub/databases/x" to "data data me.rerere.rikkahub databases x",
            "..\\..\\Windows\\evil" to "Windows evil",
            "/sdcard/DCIM/../../report" to "sdcard DCIM report",
            "..." to "Document",
            "" to "Document",
            ".hidden" to "hidden",
            "Q\u0000u\u0007a\u202Erter\nly: plan?*" to "Q u a rter ly plan",
            "Hesabat — Bakı ə" to "Hesabat — Bakı ə",
        )
        for ((raw, expected) in cases) {
            val name = DocOutput.sanitizeBaseName(raw, DocFormat.PDF)
            assertEquals("for <$raw>", expected, name)
            assertFalse(name.contains('/') || name.contains('\\') || name.any { it.isISOControl() })
            assertFalse(name.startsWith("."))
        }
        val long = DocOutput.sanitizeBaseName("x".repeat(300), DocFormat.DOCX)
        assertTrue(long.length + ".docx".length + " (99)".length <= DocOutput.MAX_NAME_CHARS)
    }

    @Test
    fun extensionFixedByFormat() {
        assertEquals("Report", DocOutput.sanitizeBaseName("Report.pdf", DocFormat.PDF))
        assertEquals("Report.PDF", DocOutput.sanitizeBaseName("Report.PDF.docx", DocFormat.DOCX))
        assertEquals("Report.pdf.docx", DocOutput.uniqueName(DocOutput.sanitizeBaseName("Report.pdf", DocFormat.DOCX), DocFormat.DOCX) { false })
        assertEquals("evil.exe.xlsx", DocOutput.uniqueName(DocOutput.sanitizeBaseName("evil.exe", DocFormat.XLSX), DocFormat.XLSX) { false })
        assertEquals("application/vnd.openxmlformats-officedocument.presentationml.presentation", DocFormat.PPTX.mime)
        val saved = DocOutput.saveToDirectory(tmp.root, "Deck.pptx", DocFormat.PPTX, byteArrayOf(1, 2, 3))
        assertTrue(saved.path.endsWith("Deck.pptx"))
        assertEquals(DocFormat.PPTX.mime, saved.mime)
        assertEquals(3L, saved.bytes)
    }

    @Test
    fun neverOverwrites() {
        val taken = setOf("Report.pdf", "Report (2).pdf")
        assertEquals("Report (3).pdf", DocOutput.uniqueName("Report", DocFormat.PDF) { it in taken })

        val first = DocOutput.saveToDirectory(tmp.root, "Plan.pdf", DocFormat.PDF, "one".toByteArray())
        val second = DocOutput.saveToDirectory(tmp.root, "Plan.pdf", DocFormat.PDF, "two".toByteArray())

        assertTrue(first.path.endsWith("Plan.pdf"))
        assertTrue(second.path, second.path.endsWith("Plan (2).pdf"))
        assertEquals("one", java.io.File(first.path).readBytes().decodeToString())
        assertEquals("two", java.io.File(second.path).readBytes().decodeToString())
    }

    @Test
    fun `the engine page opens with its CSP and dns-prefetch off, before any script`() {
        // Fix round 1, I3 (ruling N1): the policy is in the document itself, not only in the header.
        val page = DocEngine.serve(context, DOC_ENGINE_URL).data.readBytes().decodeToString()
        val head = page.substringAfter("<head>").substringBefore("</head>")
            .replace(Regex("<!--[\\s\\S]*?-->"), "")
        val tags = Regex("<[a-zA-Z][^>]*>").findAll(head).map { it.value }.toList()
        assertEquals("<meta http-equiv=\"Content-Security-Policy\" content=\"$DOC_ENGINE_CSP\">", tags[0])
        assertEquals("<meta http-equiv=\"x-dns-prefetch-control\" content=\"off\">", tags[1])
        val firstScript = tags.first { it.startsWith("<script") }
        assertEquals("<script src=\"/engine/guard.js\">", firstScript)
    }

    @Test
    fun engineNetworkBlocked() {
        // The page's policy: no connection, no inline script, the engine's own origin only.
        assertTrue(DOC_ENGINE_CSP.startsWith("default-src 'self' data: blob:;"))
        assertTrue(DOC_ENGINE_CSP.contains("connect-src 'none'"))
        assertTrue(DOC_ENGINE_CSP.contains("script-src 'self';"))
        assertFalse(DOC_ENGINE_CSP.substringAfter("script-src").substringBefore(';').contains("unsafe"))

        val engine = DocEngine.serve(context, DOC_ENGINE_URL)
        assertEquals(200, engine.statusCode)
        assertEquals(DOC_ENGINE_CSP, engine.responseHeaders["Content-Security-Policy"])
        val page = engine.data.readBytes().decodeToString()
        val scripts = Regex("<script[^>]*>").findAll(page).map { it.value }.toList()
        assertTrue(scripts.isNotEmpty() && scripts.all { it.contains("src=\"/") })
        assertTrue(page.indexOf("/engine/guard.js") in 0 until page.indexOf("/engine/engine.js"))

        val guard = DocEngine.serve(context, "https://$DOC_ENGINE_HOST/engine/guard.js")
        assertEquals(me.rerere.rikkahub.utils.WEB_SINK_GUARD_JS, guard.data.readBytes().decodeToString())
        assertEquals(200, DocEngine.serve(context, "https://$DOC_ENGINE_HOST/lib/katex/fonts/KaTeX_Main-Regular.woff2").statusCode)
        assertEquals(200, DocEngine.serve(context, "https://$DOC_ENGINE_HOST/fonts/inter.ttf").statusCode)

        val refused = listOf(
            "https://example.com/x.js",
            "http://$DOC_ENGINE_HOST/engine/engine.js",
            "https://$DOC_ENGINE_HOST:8443/engine/engine.js",
            "https://user@$DOC_ENGINE_HOST/engine/engine.js",
            "https://$DOC_ENGINE_HOST/engine/../../databases/rikka_hub",
            "https://$DOC_ENGINE_HOST/lib/katex/fonts/../../../mark.html",
            "https://$DOC_ENGINE_HOST/assets/html/mark.html",
            "https://$DOC_ENGINE_HOST/engine/unknown.js",
            "https://rikkahub.local/assets/html/mermaid.min.js",
            "file:///data/data/me.rerere.rikkahub/databases/rikka_hub",
            "content://media/external/file/1",
            "wss://$DOC_ENGINE_HOST/socket",
        )
        for (url in refused) {
            assertNull(url, docEngineRoute(url))
            val response = DocEngine.serve(context, url)
            assertEquals(url, 403, response.statusCode)
            assertEquals(url, 0, response.data.readBytes().size)
        }
    }

    @Test
    fun bridgeSizeCap() {
        assertEquals(25L * 1024 * 1024, DOC_ENGINE_MAX_OUTPUT_BYTES)
        val b64 = Base64.getEncoder()

        val ok = DocChunkCollector(maxBytes = 12)
        assertFalse(ok.accept(0, b64.encodeToString(ByteArray(6) { 1 }), false))
        assertTrue(ok.accept(1, b64.encodeToString(ByteArray(6) { 2 }), true))
        assertNull(ok.failure)
        assertEquals(12, ok.bytes().size)

        val big = DocChunkCollector(maxBytes = 12)
        big.accept(0, b64.encodeToString(ByteArray(9)), false)
        assertTrue(big.accept(1, b64.encodeToString(ByteArray(6)), false))
        assertEquals("too_large", big.failure?.code)
        assertTrue(big.bytes().size <= 12)

        val order = DocChunkCollector()
        assertTrue(order.accept(1, b64.encodeToString(ByteArray(3)), true))
        assertEquals("bridge_error", order.failure?.code)

        val error = DocChunkCollector()
        assertTrue(error.accept(-1, "docx failed", true))
        assertEquals("engine_error", error.failure?.code)
        assertEquals("docx failed", error.failure?.message)

        // The page counts diagrams where it renders them and names the cap it hit.
        val diagrams = DocChunkCollector()
        assertTrue(diagrams.accept(-1, "too_many_diagrams: at most 40 chart and mermaid blocks in one document", true))
        assertEquals("too_many_diagrams", diagrams.failure?.code)
        assertEquals("at most 40 chart and mermaid blocks in one document", diagrams.failure?.message)

        val garbage = DocChunkCollector()
        assertTrue(garbage.accept(0, "%%%not base64%%%", true))
        assertEquals("bridge_error", garbage.failure?.code)
    }

    @Test
    fun imagesOnlyFromAllowedRoots() {
        val documents = tmp.newFolder("Documents", "Axon")
        val pictures = tmp.newFolder("Pictures", "Axon")
        val dcim = tmp.newFolder("DCIM", "Camera")
        val chatDir = tmp.newFolder("files", "upload")
        val inDocs = java.io.File(documents, "logo.png").apply { writeBytes(ByteArray(10)) }
        val inPictures = java.io.File(pictures, "photo.jpg").apply { writeBytes(ByteArray(10)) }
        val inDcim = java.io.File(dcim, "IMG_1.jpg").apply { writeBytes(ByteArray(10)) }
        val chatFile = java.io.File(chatDir, "abc.webp").apply { writeBytes(ByteArray(10)) }
        val otherChat = java.io.File(chatDir, "other.png").apply { writeBytes(ByteArray(10)) }
        val notPicture = java.io.File(documents, "notes.txt").apply { writeBytes(ByteArray(10)) }
        val roots = listOf(documents, pictures).map { it.canonicalPath.replace('\\', '/') }
        val chat = DocImages.chatFileSet(listOf("file://" + chatFile.path))

        fun allowed(path: String) = DocImages.resolve(path, chat, roots) is DocImages.Resolution.Allowed

        assertTrue(allowed(inDocs.path))
        assertTrue(allowed(inPictures.path))
        assertTrue(allowed("file://" + chatFile.path))
        assertFalse("his camera roll", allowed(inDcim.path))
        assertFalse("another chat's file", allowed(otherChat.path))
        assertFalse("not a picture", allowed(notPicture.path))
        assertFalse("out through ..", allowed(java.io.File(documents, "../../DCIM/Camera/IMG_1.jpg").path))
        assertFalse("relative", allowed("logo.png"))
        assertFalse("missing", allowed(java.io.File(documents, "gone.png").path))
        val big = java.io.File(documents, "huge.png").apply { writeBytes(ByteArray((DocImages.MAX_IMAGE_BYTES + 1).toInt())) }
        assertFalse("over the cap", allowed(big.path))
    }
}
