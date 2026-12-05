package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M21 - local style analysis, directive derivation, injection and wiring. */
class StyleSignalsTest {

    @Test
    fun `derivation needs a minimum sample window`() {
        assertNull(deriveStyleDirective(analyzeStyle(List(4) { "hey there" })))
        assertNull(deriveStyleDirective(analyzeStyle(emptyList())))
    }

    @Test
    fun `short casual emoji-rich user gets a matching hint`() {
        val directive = deriveStyleDirective(analyzeStyle(List(10) { "hey lol 😄 that's cool" }))!!
        assertTrue(directive.contains("tight"))
        assertTrue(directive.contains("emoji are welcome"))
        assertTrue(directive.contains("casual"))
    }

    @Test
    fun `long detailed user gets the depth hint without any emoji line`() {
        val base =
            "Please prepare a thorough analysis of the quarterly figures and include all relevant caveats and comparative benchmarks from the previous four quarters. " +
                "Compute the variance against plan for each line item, flag anything beyond five percent, and summarise the drivers in a short executive paragraph with concrete next steps. "
        val long = base.repeat(2).trim()
        assertTrue(long.length > 400)
        val directive = deriveStyleDirective(analyzeStyle(List(8) { long }))!!
        assertTrue(directive.contains("depth beats brevity", ignoreCase = true))
        assertTrue(directive.contains("avoid emoji"))
        assertFalse(directive.contains("casual"))
    }

    @Test
    fun `language mixing surfaces in the directive`() {
        val directive = deriveStyleDirective(
            analyzeStyle(List(6) { "Salam, necəsən? Как дела?" }),
        )!!
        assertTrue(directive.contains("language"))
    }

    @Test
    fun `tracker keeps a bounded window and ignores consecutive duplicates`() {
        val tracker = StyleTracker()
        repeat(30) { tracker.record("a", "message $it") }
        assertEquals(STYLE_WINDOW_SIZE, tracker.samplesFor("a").size)
        val before = tracker.samplesFor("a").size
        tracker.record("a", "message 29")
        assertEquals(before, tracker.samplesFor("a").size) // regenerate-style duplicate skipped
        assertEquals(emptyList<String>(), tracker.samplesFor("b"))
    }

    @Test
    fun `injection composes and the loop wires override first`() {
        assertTrue(buildStylePrompt("Be brief.").contains("Mirror the user's own habits"))
        assertEquals("", buildStylePrompt(null))
        assertEquals("", buildStylePrompt("   "))
        val loop = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        assertTrue(loop.contains("stylePrompt + memoryPrompt"))
        assertTrue(loop.contains("assistant.styleDirective?.takeIf"))
        assertTrue(loop.contains("StyleTracker.shared.record"))
        val model = java.io.File("src/main/java/me/rerere/rikkahub/data/model/Assistant.kt").readText().replace("\r\n", "\n")
        assertTrue(model.contains("val styleDirective: String? = null"))
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantDetailPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("R.string.assistant_page_style"))
    }
}
