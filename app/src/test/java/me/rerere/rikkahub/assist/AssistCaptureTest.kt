package me.rerere.rikkahub.assist

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A1 (SOTA round) - pins the pure logic behind the assist panel: text cleanup, the
 * context-dedupe/cap, the model-facing render, and the message-parts contract.
 */
class AssistCaptureTest {

    @Test
    fun `cleanScreenText collapses whitespace and drops noise`() {
        assertEquals("hello world", cleanScreenText("  hello \n world "))
        assertNull(cleanScreenText("a"))
        assertNull(cleanScreenText("···"))
        assertNull(cleanScreenText(null))
        assertEquals("42", cleanScreenText(" 42 "))
    }

    @Test
    fun `dedupeScreenTexts preserves order and enforces the cap`() {
        assertEquals(listOf("a", "b", "c"), dedupeScreenTexts(listOf("a", "b", "a", "c")))

        val capped = dedupeScreenTexts(
            listOf("x".repeat(10), "y".repeat(10), "z".repeat(10)),
            maxChars = 25,
        )
        assertEquals(2, capped.size)
    }

    @Test
    fun `renderScreenContext includes header url texts and focused field`() {
        val ctx = AssistContext(
            packageName = "com.android.chrome",
            appLabel = "Chrome",
            webUri = "https://example.com/a",
            screenTexts = listOf("Title of the page", "Some paragraph"),
            focusedText = "draft reply text",
        )
        val rendered = renderScreenContext(ctx)
        assertTrue(rendered.startsWith("[Screen context — Chrome (com.android.chrome)]"))
        assertTrue(rendered.contains("Page: https://example.com/a"))
        assertTrue(rendered.contains("Title of the page"))
        assertTrue(rendered.contains("Currently editing: draft reply text"))
    }

    @Test
    fun `renderScreenContext falls back when no text and respects the cap`() {
        val empty = renderScreenContext(AssistContext(packageName = "x.y"))
        assertTrue(empty.contains("(no readable text was captured)"))

        val long = renderScreenContext(
            AssistContext(screenTexts = List(50) { "line $it " + "x".repeat(100) }),
            maxChars = 300,
        )
        assertTrue("rendered ${long.length} chars", long.length <= 300)
    }

    @Test
    fun `buildAssistParts adds context only when there is something to say`() {
        val instruction = "Summarize"

        assertEquals(1, buildAssistParts(instruction, null).size)
        assertEquals(
            "package name alone is not model context",
            1,
            buildAssistParts(instruction, AssistContext(packageName = "x")).size,
        )

        val withText = buildAssistParts(instruction, AssistContext(screenTexts = listOf("hi there")))
        assertEquals(2, withText.size)
        assertTrue(withText[1] is UIMessagePart.Text)

        val withShot = buildAssistParts(
            instruction,
            AssistContext(screenTexts = listOf("hi there")),
            screenshotUri = "file:///tmp/a.jpg",
        )
        assertEquals(3, withShot.size)
        assertTrue(withShot[2] is UIMessagePart.Image)

        val textOff = buildAssistParts(
            instruction,
            AssistContext(screenTexts = listOf("hi")),
            includeText = false,
        )
        assertEquals(1, textOff.size)
    }
}
