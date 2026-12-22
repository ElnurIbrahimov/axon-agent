package me.rerere.rikkahub.data.ai.transformers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Coverage for [DocumentAsPromptTransformer.resolveWorkspacePathForFile] — the pure,
 * android.net.Uri-free part of the path-advertising gate shared by Document and Image parts
 * (issue #37, second bullet: generated images should be advertised the same way uploaded
 * documents are, but only for files that really live under filesDir/upload).
 *
 * Note: the android.net.Uri parsing step (`String.toUri()`) that sits in front of this
 * function is NOT covered here. The :app module's JVM unit tests run against the unmocked
 * Android stub jar (no Robolectric, no `unitTests.isReturnDefaultValues`), so
 * `android.net.Uri.parse` throws and is swallowed by the surrounding `runCatching`, making
 * `data:`/`http(s)` vs. `file:` URLs indistinguishable in this test environment (see the same
 * caveat in DownloadToolTest.kt). That parsing step is exercised implicitly by production use;
 * this test covers the part that is actually testable in isolation: given a real local file,
 * is it inside the upload folder, and if so what workspace path is advertised.
 */
class DocumentAsPromptTransformerTest {

    @Test
    fun `file inside the upload folder resolves to its workspace path`() {
        val file = File(File("/data/user/0/pkg/files/upload"), "abc.png")
        val path = DocumentAsPromptTransformer.resolveWorkspacePathForFile(file)
        assertEquals("/upload/abc.png", path)
    }

    @Test
    fun `file outside the upload folder resolves to null`() {
        val file = File(File("/data/user/0/pkg/files/other"), "abc.png")
        val path = DocumentAsPromptTransformer.resolveWorkspacePathForFile(file)
        assertNull(path)
    }

    @Test
    fun `file with no parent resolves to null`() {
        val file = File("abc.png")
        val path = DocumentAsPromptTransformer.resolveWorkspacePathForFile(file)
        assertNull(path)
    }

    @Test
    fun `scanned PDFs route through the OCR fallback`() {
        // improve-10 M15 - source pin: the PDF branch must use the detailed parse + render
        // the empty pages through the shared OCR path, and surface the outcome honestly.
        val src = File(
            "src/main/java/me/rerere/rikkahub/data/ai/transformers/DocumentAsPromptTransformer.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(src.contains("parsePdfWithOcrFallback(file)"))
        assertTrue(src.contains("PdfParser.parsePdfDetailed(file)"))
        assertTrue(src.contains("PdfParser.renderPageToPng(file, pageIndex, png)"))
        assertTrue(src.contains("OcrTransformer.performOcr("))
        assertTrue(src.contains("had no readable text layer"))
    }

    @Test
    fun `the block holds the document character for character`() {
        val content = "|  | 5 | 7 |\n  | indented |\n\t|tab\n\nplain\r\n    four spaces  \n"
        assertEquals(
            "<UploadFile name=\"sheet.xlsx\" path=\"/upload/abc.xlsx\">\n```\n$content\n```\n</UploadFile>",
            uploadFileBlock("sheet.xlsx", "/upload/abc.xlsx", content),
        )
        assertEquals("<UploadFile name=\"a.txt\">\n```\n|x\n```\n</UploadFile>", uploadFileBlock("a.txt", null, "|x"))
    }

    @Test
    fun `an image is named with its path only`() {
        assertEquals("<UploadFile name=\"abc.png\" path=\"/upload/abc.png\" />", uploadFileBlock("abc.png", "/upload/abc.png", null))
    }
}
