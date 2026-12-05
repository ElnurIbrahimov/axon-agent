package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.LocalAppSurfaces
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A citation marker renders as a chip with the source's domain. MarkdownBlock parses once
 * during composition and again on a background flow; the second parse used to empty the
 * paragraph's chip map while the cached text still referenced the chips, so every citation
 * drew the U+FFFD replacement glyph.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CitationChipRenderTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a citation chip survives the background re-parse`() {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MarkdownBlock(content = "Prices rose [citation,example.com](abc123) last week.")
            }
        }

        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()

        compose.onNodeWithText("example.com", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `an html link and inline code take their colours from the theme`() {
        val codeFill = Color(0xFFE4D9C3)
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings.dummy(),
                LocalAppSurfaces provides ClaySurfacesLight.copy(raised = codeFill, onAccentContainer = LINK),
            ) {
                MaterialTheme(colorScheme = lightColorScheme(primary = PRIMARY)) {
                    SimpleHtmlBlock(html = "<p>See <a href=\"https://example.com\">the docs</a> and <code>run()</code>.</p>")
                }
            }
        }
        compose.waitForIdle()

        assertEquals(LINK, drawnColourOver("the docs"))
        assertEquals(listOf(codeFill), spansOver("the docs", "run()").mapNotNull { it.background.takeIf { c -> c != Color.Unspecified } })
    }

    @Test
    fun `a markdown link takes the accent text colour, not primary`() {
        setLinkContent("See [the docs](https://example.com) today.")

        assertEquals(LINK, drawnColourOver("the docs"))
    }

    @Test
    fun `a link in markdown that carries html takes the accent text colour, not primary`() {
        setLinkContent("See [the docs](https://example.com) and <b>this</b>.")

        assertEquals(LINK, drawnColourOver("the docs"))
    }

    @Test
    fun `a bare url takes the accent text colour, not primary`() {
        setLinkContent("See https://example.com/docs today.")

        assertEquals(LINK, drawnColourOver("https://example.com/docs"))
    }

    @Test
    fun `an angle-bracket autolink takes the accent text colour, not primary`() {
        setLinkContent("See <https://example.com/docs> today.")

        assertEquals(LINK, drawnColourOver("https://example.com/docs"))
    }

    private fun setLinkContent(markdown: String) {
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings.dummy(),
                LocalAppSurfaces provides ClaySurfacesLight.copy(onAccentContainer = LINK),
            ) {
                MaterialTheme(colorScheme = lightColorScheme(primary = PRIMARY)) {
                    MarkdownBlock(content = markdown)
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun spansOver(node: String, word: String = node): List<SpanStyle> {
        val text = compose.onNodeWithText(node, substring = true, useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val at = text.text.indexOf(word)
        return text.spanStyles.filter { it.start <= at && at + word.length <= it.end }.map { it.item }
    }

    /**
     * The colour the word is drawn in: the last colour span over it wins. Material's Text gives a
     * LinkAnnotation without styles a primary span of its own, ahead of the renderer's span.
     */
    private fun drawnColourOver(word: String) =
        spansOver(word).mapNotNull { it.color.takeIf { c -> c != Color.Unspecified } }.last()

    private companion object {
        val LINK = Color(0xFF1B6E5A)
        val PRIMARY = Color(0xFF8A2BE2)
    }
}
