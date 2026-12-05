package me.rerere.rikkahub.data.ai.media

import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic coverage for the extracted media store: filename building, entity shape, and
 * sanitization edges (the ImgGen suite keeps covering the path-segment cases).
 */
class GeneratedMediaStoreTest {

    @Test fun `filename combines timestamp, sanitized model and index`() {
        val name = buildImageFilename(1700000000000L, "google/gemini-2.5-flash-image-preview", 2)
        assertEquals("1700000000000_google_gemini-2.5-flash-image-preview_2.png", name)
        assertTrue(name.endsWith(".png"))
    }

    @Test fun `filename sanitizes control characters`() {
        val name = buildImageFilename(1L, "bad\u0007name", 0)
        assertEquals("1_bad_name_0.png", name)
    }

    @Test fun `entity carries gallery fields through`() {
        val entity = buildGenMediaEntity(
            relativePath = "images/123_model_0.png",
            modelId = "model-x",
            prompt = "a prompt",
            createAt = 42L,
            type = GenMediaEntity.TYPE_IMAGE_EDIT,
            sourcePaths = "/a.png\n/b.png",
        )
        assertEquals("images/123_model_0.png", entity.path)
        assertEquals("model-x", entity.modelId)
        assertEquals("a prompt", entity.prompt)
        assertEquals(42L, entity.createAt)
        assertEquals(GenMediaEntity.TYPE_IMAGE_EDIT, entity.type)
        assertEquals("/a.png\n/b.png", entity.sourcePaths)
    }

    @Test fun `sanitize keeps plain names untouched`() {
        assertEquals("gpt-image-1", sanitizeFilenameComponent("gpt-image-1"))
    }
}
