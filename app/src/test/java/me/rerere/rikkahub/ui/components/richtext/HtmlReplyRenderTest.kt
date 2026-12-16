package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ArtifactDAO
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.utils.stripMarkdown
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import kotlin.math.abs

/**
 * B6: one renderer for every reply. A reply with HTML in it used to switch whole to a second
 * renderer that had no find-in-chat, read-along, fade or caret, and whose HTML parser ate words
 * such as `<String>`. Now MarkdownBlock draws it: the tags it knows as blocks or styles, the text
 * inside them as Markdown, and every other tag as the text it is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HtmlReplyRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val fx = StreamFx(mutableLongStateOf(0L), mutableFloatStateOf(1f))
    private val noCitation: (String) -> Unit = {}

    @Before
    fun startDependencies() {
        // A code block looks up saved pages in the gallery; nothing here is read or written.
        val noArtifacts = Proxy.newProxyInstance(ArtifactDAO::class.java.classLoader, arrayOf(ArtifactDAO::class.java)) { _, _, _ ->
            null
        } as ArtifactDAO
        startKoin { modules(module { single { ArtifactRepository(noArtifacts) } }) }
    }

    @After
    fun stopDependencies() {
        stopKoin()
    }

    private fun show(
        streaming: Boolean = false,
        search: ChatSearchHighlight? = null,
        spoken: String? = null,
        fullWidth: Boolean = false,
        markdown: () -> String,
    ) {
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings.dummy(),
                LocalNavController provides Navigator(mutableListOf()),
                LocalChatSearch provides search,
                LocalSpokenText provides spoken,
                LocalStreamFx provides (if (streaming) fx else null),
                LocalReplyStreaming provides streaming,
            ) {
                MaterialTheme(colorScheme = lightColorScheme(primary = PRIMARY, onSurfaceVariant = MUTED)) {
                    MarkdownBlock(
                        content = markdown(),
                        modifier = if (fullWidth) Modifier.fillMaxWidth() else Modifier,
                        onClickCitation = noCitation,
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    /** The drawn text of the one text node reading [text]. */
    private fun drawn(text: String, substring: Boolean = false): AnnotatedString =
        compose.onNodeWithText(text, substring = substring, useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsProperties.Text].single()

    /** The styles drawn over the first [word] of this text. */
    private fun AnnotatedString.stylesOver(word: String): List<SpanStyle> {
        val at = text.indexOf(word)
        assertTrue("\"$word\" is not in \"$text\"", at >= 0)
        return spanStyles.filter { it.start <= at && at + word.length <= it.end }.map { it.item }
    }

    private fun layoutOf(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.first()
    }

    private fun carets() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(StreamCaret), useUnmergedTree = true)

    private fun progressAt(value: Float) = SemanticsMatcher("a progress bar at $value") { node ->
        node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.let { abs(it.current - value) < 0.001f } == true
    }

    // MD1: a tag this renderer does not draw is text

    @Test
    fun `a word in angle brackets is drawn as written`() {
        show { "Use List<String> here and a<b and c>d too." }
        compose.onNodeWithText("Use List<String> here and a<b and c>d too.").assertExists()
    }

    @Test
    fun `a lone mention of a tag drawn elsewhere keeps its text`() {
        show { "Then wrap it in a <div> first.\n\nIn this layout a <table> is slow." }
        compose.onNodeWithText("Then wrap it in a <div> first.").assertExists()
        compose.onNodeWithText("In this layout a <table> is slow.").assertExists()
    }

    @Test
    fun `a line that starts with a lone tag and prose keeps its text`() {
        show { "<div> is a block element.\n\n<table> is slow on phones." }
        compose.onNodeWithText("<div> is a block element.").assertExists()
        compose.onNodeWithText("<table> is slow on phones.").assertExists()
    }

    @Test
    fun `a closing tag that ends html opened above is structure, and is not shown`() {
        show {
            "<details>\n<summary>More</summary>\n\nThe hidden part.</details>\n\n" +
                "<div align=\"center\">\n\nCentred text.</div>\n\nAfter."
        }
        compose.onNodeWithText("More").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("The hidden part.", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Centred text.", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("</", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("After.").assertExists()
    }

    @Test
    fun `sup and kbd are drawn as styles beside a tag drawn as text`() {
        show { "E = mc<sup>2</sup> for a Vec<u8>, then press <kbd>Ctrl</kbd>." }
        val text = drawn("E = mc2 for a Vec<u8>, then press Ctrl.")
        assertTrue(text.stylesOver("2").any { it.baselineShift == BaselineShift.Superscript })
        assertTrue(text.stylesOver("Ctrl").any { it.fontFamily == JetbrainsMono })
    }

    @Test
    fun `an html block of tags this renderer does not draw reads as text, the Markdown in it drawn`() {
        show { "<aside>\n**Title** here\n</aside>" }
        val text = drawn("Title here", substring = true)
        assertEquals("<aside>\nTitle here\n</aside>", text.text)
        assertTrue(text.stylesOver("Title").any { it.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun `a centred div around an image shows the image in the middle and no tag`() {
        // The README way to put a logo on top.
        // As wide as the chat column, the way a reply is drawn.
        show(fullWidth = true) { "<div align=\"center\">\n  <img src=\"https://img.example/logo.png\" alt=\"Project logo\">\n</div>\n\nBelow it." }
        val chip = RuntimeEnvironment.getApplication().getString(R.string.image_load_remote, "img.example")
        compose.onNodeWithText(chip).assertExists()
        compose.onAllNodesWithText("div", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("<img", substring = true, useUnmergedTree = true).assertCountEquals(0)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val image = compose.onNodeWithText(chip).fetchSemanticsNode().boundsInRoot
        assertTrue("image centre ${image.center.x}, line centre ${root.center.x}", abs(image.center.x - root.center.x) < 2f)
    }

    @Test
    fun `a centred paragraph tag shows its words in the middle and no tag`() {
        show(fullWidth = true) { "<p align=\"center\">Centred words</p>\n\nAfter them." }
        compose.onNodeWithText("Centred words", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("<p", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("</p>", substring = true, useUnmergedTree = true).assertCountEquals(0)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val words = compose.onNodeWithText("Centred words", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // Centred words, not a full-width box whose middle is the line's middle.
        assertTrue("words ${words.width} wide on a ${root.width} line", words.width < root.width / 2)
        assertTrue("words centre ${words.center.x}, line centre ${root.center.x}", abs(words.center.x - root.center.x) < 2f)
    }

    // MD2: the tags drawn as blocks, inside the one renderer

    @Test
    fun `a details block shows its summary, and the Markdown it holds once opened`() {
        show {
            "Before.\n\n<details>\n<summary>Show answer</summary>\n\nThe answer is **42**.\n\n" +
                "- first point\n- second point\n\n</details>\n\nAfter."
        }
        compose.onNodeWithText("Show answer", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("The answer is 42.", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("After.").assertExists()
        compose.onAllNodesWithText("details", substring = true, useUnmergedTree = true).assertCountEquals(0)

        compose.onNodeWithText("Show answer").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()

        assertTrue(drawn("The answer is 42.").stylesOver("42").any { it.fontWeight == FontWeight.SemiBold })
        compose.onNodeWithText("second point", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `a details still being written is drawn open, and shuts to its default once its end tag comes`() {
        var content by mutableStateOf("Intro.\n\n<details>\n<summary>Steps</summary>\n\nFirst step is being writ")
        show(streaming = true) { content }
        // What is being written can be read, with the caret after it.
        compose.onNodeWithText("First step is being writ", useUnmergedTree = true).assertExists()
        carets().assertCountEquals(1)

        compose.runOnIdle { content = "Intro.\n\n<details>\n<summary>Steps</summary>\n\nFirst step is done.\n\n</details>\n\nAfter." }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("After.", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()

        compose.onNodeWithText("Steps", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("First step is done.", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `an html table is drawn as a reply table, its cells read as Markdown`() {
        show { "<table>\n<tr><th>Name</th><th>Score</th></tr>\n<tr><td>**Alice**</td><td>90</td></tr>\n</table>" }
        compose.onNodeWithText("Name").assertExists()
        compose.onNodeWithText("90").assertExists()
        val alice = compose.onNodeWithText("Alice").fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertTrue(alice.stylesOver("Alice").any { it.fontWeight == FontWeight.SemiBold })
        compose.onNodeWithContentDescription("Open full screen").assertExists()
    }

    @Test
    fun `a line break in a table cell starts a new line`() {
        show { "| a | b |\n|---|---|\n| x<br>y | z<br/>w |" }
        compose.onNodeWithText("x\ny").assertExists()
        compose.onNodeWithText("z\nw").assertExists()
    }

    @Test
    fun `a progress bar shows how far it is`() {
        show { "Upload:\n\n<progress value=\"30\" max=\"100\"></progress>" }
        compose.onNode(progressAt(0.3f)).assertExists()
    }

    @Test
    fun `a styled span and a font tag draw in their colour`() {
        show { "A <span style=\"color: #ff0000\">red</span> and <font color=\"blue\">blue</font> word." }
        val text = drawn("A red and blue word.")
        assertTrue(text.stylesOver("red").any { it.color == Color(0xFFFF0000) })
        assertTrue(text.stylesOver("blue").any { it.color == Color(0xFF0000FF) })
    }

    @Test
    fun `an image tag inside a paragraph waits for a tap like every reply image`() {
        show { "See <img src=\"https://img.example/q.png\" alt=\"Quarterly chart\"> here." }
        val chip = RuntimeEnvironment.getApplication().getString(R.string.image_load_remote, "img.example")
        compose.onNodeWithText(chip).assertExists()
        compose.onNodeWithText("<img", substring = true).assertDoesNotExist()
    }

    @Test
    fun `search lights its words in a reply that holds html`() {
        show(search = ChatSearchHighlight("answer", SEARCH_BACKGROUND, SEARCH_INK)) {
            "<details>\n<summary>Notes</summary>\n\nHidden notes.\n\n</details>\n\n" +
                "The <span style=\"color:red\">answer</span> is here, in List<T> form."
        }
        val text = drawn("The answer is here, in List<T> form.")
        assertTrue(text.stylesOver("answer").any { it.background == SEARCH_BACKGROUND })
    }

    @Test
    fun `read-along lights the sentence being read in a reply that holds html`() {
        show(spoken = "The second sentence is read now.") {
            "Press <kbd>Ctrl</kbd> to copy a Vec<u8>.\n\nThe second sentence is read now."
        }
        val text = drawn("The second sentence is read now.")
        assertTrue(text.spanStyles.any { it.item.background == PRIMARY.copy(alpha = 0.18f) })
    }

    @Test
    fun `html arriving mid-stream keeps the caret and the paragraph already drawn`() {
        var content by mutableStateOf("The first paragraph is done.\n\nThe second one is being")
        show(streaming = true) { content }
        carets().assertCountEquals(1)
        val before = paragraphBuildCount

        compose.runOnIdle { content = "The first paragraph is done.\n\nThe second one is being written with List<String> in it" }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("List<String>", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()

        carets().assertCountEquals(1)
        // Only the paragraph being written is built again; the finished one keeps its text.
        assertEquals(1, paragraphBuildCount - before)
    }

    @Test
    fun `a reply being written whose last line is html still draws its caret there`() {
        show(streaming = true) { "Done.\n\n<String> is the type being" }
        compose.onNodeWithText("<String> is the type being", useUnmergedTree = true).assertExists()
        carets().assertCountEquals(1)
    }

    // MD3: what the second renderer got wrong is gone with it

    @Test
    fun `an unfinished code block in a reply with html is not drawn as finished`() {
        show(streaming = true) { "Run it with <kbd>Ctrl</kbd> on a Map<K>:\n\n```kotlin\nval a = 1\nval b = 2\n" }
        // Its header counts the lines being written ("kotlin · Writing · 2 lines"); a block claimed
        // finished would show none.
        val writing = compose.onAllNodesWithText("Writing", substring = true, useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("the block says it is being written", writing.isNotEmpty())
    }

    @Test
    fun `a quote in a reply with html is drawn like every quote, upright and muted`() {
        show { "> A quoted line about a Vec<u8> value." }
        val style = layoutOf("A quoted line").layoutInput.style
        assertEquals(MUTED, style.color)
        assertTrue("the quote is upright", style.fontStyle != FontStyle.Italic)
    }

    // B6 fix round 1

    @Test
    fun `a tag still being written never shows as text`() {
        show(streaming = true) { "Here is the chart: <img src=\"https://img.example/chart.pn" }
        compose.onNodeWithText("Here is the chart:", substring = true, useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("<img", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `a comment with a blank line in it stays hidden as the reply grows past it`() {
        val intro = "Intro paragraph that is long enough to stay. ".repeat(14) + "\n\n"
        var content by mutableStateOf(intro + "<!-- Draft notes:\n\nremember")
        show(streaming = true) { content }
        compose.runOnIdle { content = intro + "<!-- Draft notes:\n\nremember to cite -->\n\nFinal answer." }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("Final answer.", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("remember", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `a details keeps what was tapped while it grows and when its end tag arrives`() {
        var content by mutableStateOf("<details open>\n<summary>Steps</summary>\nFirst step is being writ")
        show(streaming = true) { content }
        compose.onNodeWithText("First step is being writ", substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Steps").performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onAllNodesWithText("First step", substring = true, useUnmergedTree = true).assertCountEquals(0)

        compose.runOnIdle { content = "<details open>\n<summary>Steps</summary>\nFirst step is done.\n</details>\n\nAfter." }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("After.", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        // Shut by his tap, it stays shut: closing it did not draw it again from scratch.
        compose.onAllNodesWithText("First step", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `a lone tag at the start of a line inside a details keeps its words and the blocks after it`() {
        show { "<details open>\n<summary>Notes</summary>\n\n<table> is slow on phones.\n\nUse a list instead.\n\n</details>" }
        compose.onNodeWithText("<table> is slow on phones.", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Use a list instead.", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `markdown written with blank lines inside a cell of a details is drawn`() {
        show { "<details open>\n<summary>S</summary>\n<table><tr><td>\n\nCell paragraph.\n\n</td></tr></table>\n\n</details>" }
        compose.onNodeWithText("Cell paragraph.", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `read-along lights a sentence whose tags are hidden on screen`() {
        val reply = "Press <kbd>Ctrl</kbd> and <span style=\"color:red\">C</span> to copy."
        // What read-along speaks: the reply's plain text, as TTS makes it.
        show(spoken = reply.stripMarkdown()) { reply }
        val text = drawn("Press Ctrl and C to copy.")
        assertTrue(text.spanStyles.any { it.item.background == PRIMARY.copy(alpha = 0.18f) })
    }

    @Test
    fun `headings, lists, links, quotes and code written in html are drawn, not shown as tags`() {
        show(fullWidth = true) {
            "<h1 align=\"center\">Project</h1>\n\n<ul>\n<li>First point</li>\n<li>Second point</li>\n</ul>\n\n" +
                "See <a href=\"https://example.com\">the site</a> for more.\n\n" +
                "<blockquote>Quoted words</blockquote>\n\n<pre><code class=\"language-kotlin\">val answer = 42</code></pre>"
        }
        compose.onAllNodesWithText("<", substring = true, useUnmergedTree = true).assertCountEquals(0)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val heading = compose.onNodeWithText("Project", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("heading centre ${heading.center.x}, line centre ${root.center.x}", abs(heading.center.x - root.center.x) < 2f)
        compose.onNodeWithText("First point", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Second point", useUnmergedTree = true).assertExists()
        val link = drawn("See the site for more.").getLinkAnnotations(0, "See the site for more.".length).single().item
        assertEquals("https://example.com", (link as LinkAnnotation.Url).url)
        assertEquals(MUTED, layoutOf("Quoted words").layoutInput.style.color)
        compose.onNodeWithText("val answer = 42", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test
    fun `a lone span in finished prose is shown as written, and hidden while it may still be closed`() {
        show { "Wrap it in a <span> first." }
        compose.onNodeWithText("Wrap it in a <span> first.").assertExists()
    }

    @Test
    fun `a span still waiting for its end tag is not shown as text while the reply is written`() {
        show(streaming = true) { "A <span style=\"color:red\">red" }
        compose.onNodeWithText("A red", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("<span", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    // B6 fix round 2

    @Test
    fun `inside html still being written, a span or link waiting for its end tag is not shown as text`() {
        show(streaming = true) { "<div>\n<span style=\"color:red\">red words and <a href=\"https://example.com\">the lab" }
        compose.onNodeWithText("red words and the lab", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("<span", substring = true, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("<a href", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    private companion object {
        val PRIMARY = Color(0xFF3A5BA0)
        val MUTED = Color(0xFF68645B)
        val SEARCH_BACKGROUND = Color(0xFFFFE082)
        val SEARCH_INK = Color(0xFF1B1B1B)
    }
}
