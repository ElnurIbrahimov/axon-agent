package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Test

/** U8d - an attachment card says what it is and how big or long. */
class AttachmentCardTest {

    @Test
    fun `a document reads its kind and size`() {
        assertEquals("PDF · 1.2 MB", attachmentMeta("application/pdf", "report.pdf", 1_258_291))
        assertEquals("DOCX · 12 KB", attachmentMeta("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "a.docx", 12_400))
        assertEquals("CSV", attachmentMeta("text/*", "sales.csv", null))
        assertEquals("PLAIN · 300 B", attachmentMeta("text/plain", "notes", 300))
    }

    @Test
    fun `a video reads its length`() {
        assertEquals("0:42", durationLabel(42_000))
        assertEquals("12:05", durationLabel(725_400))
        assertEquals("1:02:03", durationLabel(3_723_000))
    }
}
