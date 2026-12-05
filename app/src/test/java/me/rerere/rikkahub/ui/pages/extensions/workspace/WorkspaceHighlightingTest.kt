package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import me.rerere.highlight.CodeHighlighter
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeVisualTransformation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceHighlightingTest {

    private val highlighter = CodeHighlighter()

    @Test
    fun `extensions resolve through the alias table`() {
        // Direct hits return the extension itself - the highlighter accepts every alias it
        // registers ("kt" resolves to the Kotlin grammar, "py" to Python, ...).
        assertEquals("kt", workspaceHighlightLanguage("Main.kt", highlighter))
        assertEquals("js", workspaceHighlightLanguage("app.js", highlighter))
        assertEquals("tsx", workspaceHighlightLanguage("view.tsx", highlighter))
        assertEquals("py", workspaceHighlightLanguage("train.py", highlighter))
        assertEquals("yml", workspaceHighlightLanguage("config.yml", highlighter))
        assertEquals("md", workspaceHighlightLanguage("README.md", highlighter))
        assertEquals("rs", workspaceHighlightLanguage("lib.rs", highlighter))
    }

    @Test
    fun `name-only and alias extensions resolve`() {
        assertEquals("dockerfile", workspaceHighlightLanguage("Dockerfile", highlighter))
        assertEquals("html", workspaceHighlightLanguage("index.htm", highlighter))
        assertEquals("css", workspaceHighlightLanguage("theme.scss", highlighter))
        assertEquals("svg", workspaceHighlightLanguage("icon.svg", highlighter))
    }

    @Test
    fun `unknown extensions stay plain`() {
        assertNull(workspaceHighlightLanguage("archive.xyz", highlighter))
        assertNull(workspaceHighlightLanguage("LICENSE", highlighter))
        assertNull(workspaceHighlightLanguage("script.groovy", highlighter))
    }

    @Test
    fun `transformation highlights and keeps identity offsets`() {
        val transformation = HighlightCodeVisualTransformation("kotlin", highlighter, darkMode = true)
        val input = "fun main() { val x = 1 }"
        val out = transformation.filter(AnnotatedString(input))
        assertEquals(input, out.text.text)
        assertEquals(OffsetMapping.Identity, out.offsetMapping)
        assertTrue("expected highlight spans", out.text.spanStyles.isNotEmpty())
    }

    @Test
    fun `over-cap text stays plain`() {
        val transformation = HighlightCodeVisualTransformation(
            "kotlin",
            highlighter,
            darkMode = true,
            maxHighlightLength = 8,
        )
        val out = transformation.filter(AnnotatedString("fun main() { val x = 1 }"))
        assertEquals("fun main() { val x = 1 }", out.text.text)
        assertTrue("no spans expected above the cap", out.text.spanStyles.isEmpty())
    }
}
