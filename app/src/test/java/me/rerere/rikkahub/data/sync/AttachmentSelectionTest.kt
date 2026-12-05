package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L05-8 - merging one conversation out of a backup used to import the chat
 * and none of its files, so the merged chat reported success and showed broken images.
 */
class AttachmentSelectionTest {

    private val haystack = """
        [{"role":"USER","parts":[{"image":"file:///files/images/photo-1.jpg"},
        {"document":"file:///files/upload/report.pdf"}]}]
    """.trimIndent()

    @Test
    fun `a referenced attachment is copied`() {
        assertTrue(attachmentIsReferenced(haystack, "photo-1.jpg"))
        assertTrue(attachmentIsReferenced(haystack, "report.pdf"))
    }

    @Test
    fun `an unrelated archive entry is not`() {
        assertFalse(attachmentIsReferenced(haystack, "someone-elses-photo.jpg"))
        assertFalse(attachmentIsReferenced(haystack, "notes.md"))
    }

    @Test
    fun `a blank name never matches`() {
        assertFalse(attachmentIsReferenced(haystack, ""))
    }
}
