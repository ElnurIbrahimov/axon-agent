package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fix round 1, m7: the approval card names the photo a video animates or an edit changes, by its
 * file name (cut from the front, so the name and extension survive), with the prompt.
 */
class MediaApprovalSentenceTest {

    private fun sentence(tool: String, json: String) = approvalSentence(tool, Json.parseToJsonElement(json)).text

    @Test
    fun `animating a photo names the photo`() {
        val text = sentence(
            "generate_video",
            """{"prompt":"she turns and smiles","image_path":"/storage/emulated/0/DCIM/Camera/IMG_20261204_101530_HDR_portrait_mode.jpg"}""",
        )
        assertTrue(text, text.startsWith("Animate “…"))
        assertTrue(text, text.contains("portrait_mode.jpg”"))
        assertTrue(text, text.endsWith(": “she turns and smiles”"))
        assertEquals("Make a video: “a fox in the snow”", sentence("generate_video", """{"prompt":"a fox in the snow"}"""))
    }

    @Test
    fun `an edit names its source photos`() {
        assertEquals(
            "Edit “cat.png”: “make it blue”",
            sentence("edit_image", """{"prompt":"make it blue","source_image_paths":["/sdcard/Pictures/cat.png"]}"""),
        )
        assertEquals(
            "Edit “cat.png” and 2 more: “put them together”",
            sentence("edit_image", """{"prompt":"put them together","source_image_paths":["~/cat.png","~/dog.png","~/bird.png"]}"""),
        )
    }
}
