package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.2.6 - chat citation chips are display-verified against the tool
 * results that produced the sources. The old chip showed whatever `[citation,domain]`
 * text the model authored, so a model could label a real source with a fabricated domain
 * (or invent an id) and the chip looked exactly like a verified one.
 */
class CitationNormalizationTest {

    private fun searchToolPart(itemsJson: String): UIMessagePart.Tool = UIMessagePart.Tool(
        toolCallId = "call-1",
        toolName = "search_web",
        input = """{"query":"q"}""",
        output = listOf(UIMessagePart.Text(itemsJson)),
    )

    private val searched = searchToolPart(
        """{"items":[{"id":"abc123","url":"https://www.real-source.com/page"},{"id":"def456","url":"https://other.example.org/x"}]}""",
    )

    @Test
    fun `displayed domain comes from the resolved source url, not the model text`() {
        val normalized = normalizeCitationMarkers(
            "Paris is the capital. [citation,evil-lookalike.com](abc123)",
            listOf(searched),
        )
        assertTrue(
            "the chip must show the real host: $normalized",
            normalized.contains("[citation,real-source.com](abc123)"),
        )
        assertTrue("the model-chosen domain must not survive", !normalized.contains("evil-lookalike.com"))
    }

    @Test
    fun `a fabricated citation id reads as unverified instead of a dead chip`() {
        val normalized = normalizeCitationMarkers(
            "A claim. [citation,example.com](zzzzzz)",
            listOf(searched),
        )
        assertTrue(normalized.contains("(unverified citation)"))
        assertTrue("no chip syntax survives for an unknown id", !normalized.contains("(zzzzzz)"))
    }

    @Test
    fun `www prefix is stripped and deep_research sources resolve too`() {
        val research = UIMessagePart.Tool(
            toolCallId = "call-2",
            toolName = "deep_research",
            input = "{}",
            output = listOf(
                UIMessagePart.Text("""{"sources":[{"id":"abc123","url":"https://www.news.site/a"}]}"""),
            ),
        )
        val normalized = normalizeCitationMarkers("Claim [citation,whatever](abc123)", listOf(research))
        assertTrue(normalized.contains("[citation,news.site](abc123)"))
    }

    @Test
    fun `text without citation markers is returned unchanged`() {
        val text = "Just a plain answer without sources."
        assertEquals(text, normalizeCitationMarkers(text, listOf(searched)))
    }

    @Test
    fun `no tool results means every citation is unverified`() {
        val normalized = normalizeCitationMarkers(
            "Claim [citation,example.com](abc123)",
            emptyList(),
        )
        assertEquals("Claim (unverified citation)", normalized)
    }

    @Test
    fun `eight-character production ids keep their resolved host`() {
        val searchedWithIndex = searchToolPart(
            """{"items":[{"id":"abc12300","url":"https://www.real-source.com/page"}]}""",
        )
        val normalized = normalizeCitationMarkers(
            "Claim [citation,evil-lookalike.com](abc12300)",
            listOf(searchedWithIndex),
        )
        assertTrue(
            "the chip keeps the opaque id but shows the real host: $normalized",
            normalized.contains("[citation,real-source.com](abc12300)"),
        )
        assertTrue("the model-chosen domain must not survive", !normalized.contains("evil-lookalike.com"))
    }
}
