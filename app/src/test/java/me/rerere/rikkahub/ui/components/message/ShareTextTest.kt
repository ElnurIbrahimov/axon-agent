package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Copy, share, read-aloud and previews never show raw `[citation,host](id)` codes. */
class ShareTextTest {

    private val search = UIMessagePart.Tool(
        toolCallId = "c1",
        toolName = "search_web",
        input = "{}",
        output = listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("items", buildJsonArray {
                        add(buildJsonObject { put("id", "a1"); put("url", "https://www.reuters.com/x"); put("title", "Rates held") })
                        add(buildJsonObject { put("id", "b2"); put("url", "https://bbc.co.uk/y"); put("title", "Oil rose") })
                    })
                }.toString(),
            ),
        ),
    )
    private val text = "Rates held [citation,reuters.com](a1). Oil rose [citation,bbc](b2), again [citation,x](a1). " +
        "Made up [citation,fake.com](zz)."

    @Test
    fun `shared text numbers the sources and lists them`() {
        val clean = cleanShareText(text, listOf(search))
        assertEquals(
            "Rates held [1]. Oil rose [2], again [1]. Made up.\n\nSources:\n" +
                "1. Rates held - https://www.reuters.com/x\n2. Oil rose - https://bbc.co.uk/y",
            clean,
        )
    }

    @Test
    fun `spoken text drops every marker`() {
        assertEquals("Rates held. Oil rose, again. Made up.", cleanSpokenText(text))
        assertFalse(cleanSpokenText(text).contains("citation"))
    }

    @Test
    fun `text without markers is unchanged`() {
        assertEquals("a : b", cleanShareText("a : b", emptyList()))
        assertEquals("a : b", cleanSpokenText("a : b"))
    }

    @Test
    fun `the one-pass map resolves the same as before`() {
        val sources = citationSourcesOf(listOf(search))
        assertEquals(setOf("a1", "b2"), sources.keys)
        assertEquals("[citation,reuters.com](a1) (unverified citation)",
            normalizeCitationMarkers("[citation,wrong.com](a1) [citation,x](zz)", sources))
        assertEquals(JsonPrimitive("https://bbc.co.uk/y").content, resolveCitationUrl(listOf(search), "b2"))
    }
}
