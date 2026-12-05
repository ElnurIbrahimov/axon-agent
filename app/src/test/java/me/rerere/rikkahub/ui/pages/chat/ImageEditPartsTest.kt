package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOTA round - pins the edit-image turn's message shape. */
class ImageEditPartsTest {

    @Test
    fun `edit parts carry the image first and the instruction second`() {
        val parts = buildImageEditParts("file:///tmp/img.png", "make it a watercolor")
        assertEquals(2, parts.size)
        val image = parts[0]
        assertTrue(image is UIMessagePart.Image)
        assertEquals("file:///tmp/img.png", (image as UIMessagePart.Image).url)
        val text = (parts[1] as UIMessagePart.Text).text
        assertTrue(text.contains("edit_image"))
        assertTrue(text.contains("make it a watercolor"))
    }
}
