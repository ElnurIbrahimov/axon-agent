package me.rerere.rikkahub.ui.components.message.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * SOTA round - pins the artifact detector used by the JS tool previews.
 */
class ArtifactDetectTest {

    @Test
    fun `detects doctype and bare html`() {
        assertEquals(ARTIFACT_KIND_HTML, detectArtifactKind("<!DOCTYPE html><html><body>hi</body></html>"))
        assertEquals(ARTIFACT_KIND_HTML, detectArtifactKind("<html lang=\"en\"><body>x</body></html>"))
    }

    @Test
    fun `detects svg first`() {
        assertEquals(ARTIFACT_KIND_SVG, detectArtifactKind("<svg xmlns=\"http://www.w3.org/2000/svg\"><circle r=\"4\"/></svg>"))
        assertEquals(ARTIFACT_KIND_SVG, detectArtifactKind("<svg viewBox=\"0 0 10 10\"></svg>"))
    }

    @Test
    fun `tolerates leading whitespace and case`() {
        assertEquals(ARTIFACT_KIND_HTML, detectArtifactKind("\n\n   <!doctype HTML><html></html>"))
        assertEquals(ARTIFACT_KIND_SVG, detectArtifactKind("  \t <SVG></SVG>"))
    }

    @Test
    fun `finds html after a short prefix header`() {
        assertEquals(ARTIFACT_KIND_HTML, detectArtifactKind("Generated page:\n<html><body>x</body></html>"))
    }

    @Test
    fun `plain text is not an artifact`() {
        assertNull(detectArtifactKind("console.log printed 42"))
        assertNull(detectArtifactKind("{\"logs\":\"\",\"result\":\"42\"}"))
        assertNull(detectArtifactKind(""))
        assertNull(detectArtifactKind("   "))
    }

    @Test
    fun `html buried beyond the head window is not detected`() {
        assertNull(detectArtifactKind("x".repeat(500) + "<html></html>"))
    }
}
