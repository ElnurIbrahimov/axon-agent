package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure coverage for [buildHtmlExport]: content is escaped (never raw-injected),
 * fenced code becomes <pre>, reasoning and tool calls fold into <details>, and the
 * document is self-contained.
 */
class ChatHtmlExportTest {

    @Test
    fun `html is escaped and self-contained`() {
        val html = buildHtmlExport(
            title = "Risky <script>alert(1)</script>",
            exportedAt = "2026-10-07 12:00",
            messages = listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hello <script>alert(1)</script>"))),
            ),
        )
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertFalse(html.contains("<script>alert"))
        assertTrue(html.contains("no scripts") || !html.contains("<script")) // inline CSS only, no scripts
    }

    @Test
    fun `fenced code becomes pre blocks with language stripped`() {
        val text = "before\n```kotlin\nval x = 1 < 2\n```\nafter"
        val html = buildHtmlExport(
            title = "t",
            exportedAt = "now",
            messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))),
        )
        assertTrue(html, html.contains("<code class=\"language-kotlin\">val x = 1 &lt; 2"))
        assertTrue(html.contains("<p>before</p>"))
        assertTrue(html.contains("<p>after</p>"))
    }

    @Test
    fun `a dollar sign in a link destination is not a formula`() {
        // Fix round 1, m6: `[x]($a$)` lost its href; the formula placeholder went into the attribute.
        val (text, spans) = me.rerere.rikkahub.data.documents.extractMath("see [price](https://shop.example/\$a\$ \"the \$b\$ title\") and \$c^2\$")
        assertEquals(listOf(me.rerere.rikkahub.data.documents.MathSpan("c^2", false)), spans)
        assertTrue(text, text.contains("[price](https://shop.example/\$a\$ \"the \$b\$ title\")"))
        val html = buildHtmlExport("t", "now", listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("[x](https://a.example/\$a\$)")))), math = { "<math><mi>x</mi></math>" })
        assertTrue(html, html.contains("href=\"https://a.example/\$a\$\""))
        assertFalse(html, html.contains("<math"))
    }

    @Test
    fun chatHtmlExportRendersMarkdown() {
        // D10: the reply's Markdown renders (it used to print raw ** and | | rows), math becomes
        // MathML from the engine, raw HTML and pictures never load, and the page is the light print theme.
        val text = "# Plan\n\n**Bold** and *soft* with `code`.\n\n| Ad | Məbləğ |\n|---|---:|\n| Kirayə | 1200 |\n\n" +
            "Energy: \$E = mc^2\$ costs \$5 and \$10.\n\n\$\$\n\\sum_{i=1}^n i\n\$\$\n\n" +
            "<img src=\"https://tracker.example/p.png\"> ![logo](https://cdn.example/logo.png) [ok](javascript:alert(1))"
        val seen = mutableListOf<me.rerere.rikkahub.data.documents.MathSpan>()
        val html = buildHtmlExport(
            title = "t",
            exportedAt = "now",
            messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))),
            math = { span -> seen += span; "<math><mi>x</mi></math>" },
        )

        assertTrue(html, html.contains("<h1>Plan</h1>"))
        assertTrue(html.contains("<strong>Bold</strong>"))
        assertTrue(html.contains("<em>soft</em>"))
        assertTrue(html.contains("<table>"))
        assertTrue(html.contains("Kirayə"))
        assertFalse("no raw markdown left", html.contains("**Bold**"))
        assertEquals(listOf(me.rerere.rikkahub.data.documents.MathSpan("E = mc^2", false), me.rerere.rikkahub.data.documents.MathSpan("\\sum_{i=1}^n i", true)), seen)
        assertTrue("dollar amounts stay text", html.contains("costs ${'$'}5 and ${'$'}10"))
        assertTrue(html.contains("<div class=\"math-display\"><math>"))
        assertFalse("no picture or tracker loads", html.contains("<img"))
        assertTrue(html.contains("&lt;img src="))
        assertTrue(html, html.contains("[logo]"))
        assertFalse(html, html.contains("href=\"javascript"))
        assertTrue("light print theme", html.contains("background:#ffffff") && html.contains("@page{size:A4"))

        // Without the engine the formula stays readable as TeX.
        val plain = buildHtmlExport("t", "now", listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("x \$a^2\$ y")))))
        assertTrue(plain, plain.contains("<code class=\"math\">a^2</code>"))
    }

    @Test
    fun `reasoning and tool calls fold into details cards`() {
        val html = buildHtmlExport(
            title = "t",
            exportedAt = "now",
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning(reasoning = "step 1"),
                        UIMessagePart.Tool(
                            toolCallId = "c1",
                            toolName = "web_search",
                            input = "{\"q\":\"x\"}",
                            output = listOf(UIMessagePart.Text("plain result")),
                        ),
                    ),
                ),
            ),
        )
        assertTrue(html.contains("<summary>Reasoning</summary>"))
        assertTrue(html.contains("step 1"))
        assertTrue(html.contains("<summary>Tool: web_search</summary>"))
        assertTrue(html.contains("plain result"))
        assertTrue(html.contains("&quot;q&quot;"))
    }

    // ---- audit/rooms P5 - an export must say who spoke ----

    @Test
    fun `a room export labels each turn with its member`() {
        val writer = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
        val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
        val html = buildHtmlExport(
            title = "Release plan",
            exportedAt = "2026-10-28 21:00",
            messages = listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("who ships it?"))),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    speakerId = writer,
                    parts = listOf(UIMessagePart.Text("I'll draft the notes")),
                ),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    speakerId = coder,
                    parts = listOf(UIMessagePart.Text("I'll cut the build")),
                ),
            ),
            speakerNames = mapOf(writer to "Writer", coder to "Coder"),
        )

        assertTrue(html.contains("<div class=\"role\">Writer</div>"))
        assertTrue(html.contains("<div class=\"role\">Coder</div>"))
        assertTrue(html.contains("<div class=\"role\">User</div>"))
    }

    @Test
    fun `an export without speaker names keeps the legacy labels`() {
        val html = buildHtmlExport(
            title = "1:1",
            exportedAt = "2026-10-28 21:00",
            messages = listOf(
                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("hi"))),
            ),
        )
        assertTrue(html.contains("<div class=\"role\">Assistant</div>"))
    }

    @Test
    fun `the markdown label falls back safely`() {
        val writer = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
        val unknown = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))
        val byWriter = UIMessage(role = MessageRole.ASSISTANT, speakerId = writer, parts = emptyList())
        val byStranger = UIMessage(role = MessageRole.ASSISTANT, speakerId = unknown, parts = emptyList())
        val names = mapOf(writer to "Writer")

        assertEquals("**User**", exportSpeakerLabel(user, names))
        assertEquals("**Writer**", exportSpeakerLabel(byWriter, names))
        // A member the settings no longer know about must not print a raw uuid.
        assertEquals("**Assistant**", exportSpeakerLabel(byStranger, names))
    }
}
