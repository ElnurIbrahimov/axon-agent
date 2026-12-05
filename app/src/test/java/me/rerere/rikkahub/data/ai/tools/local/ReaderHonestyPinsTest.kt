package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ten-lens 04-P3 - file-level pins for the reader honesty batch: the render branch windows
 * by start_index, and the PDF byte-cap failure is distinguished from a scanned document.
 */
class ReaderHonestyPinsTest {

    private fun read(path: String) = File(path).readText().replace("\r\n", "\n")

    @Test
    fun `render branch windows by start_index and reports the continuation`() {
        val src = read("src/main/java/me/rerere/rikkahub/data/ai/tools/local/WebExtractTool.kt")
        assertTrue(src.contains("val window = rendered.drop(startIndex).take(maxChars)"))
        assertTrue(src.contains("put(\"next_start_index\", startIndex + window.length)"))
    }

    @Test
    fun `pdf byte-cap failure is distinguished from a scanned document`() {
        val src = read("src/main/java/me/rerere/rikkahub/data/ai/tools/local/WebFetchTool.kt")
        assertTrue(src.contains("buildPdfCappedEnvelope"))
        assertTrue(src.contains("pdf_over_byte_cap"))
        assertTrue(src.contains("PageReader.PDF_BYTE_CAP / (1024 * 1024)"))
    }
}
