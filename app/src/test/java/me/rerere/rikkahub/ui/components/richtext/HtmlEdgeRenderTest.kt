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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ArtifactDAO
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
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
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * B9c: the renderer's HTML edge cases, drawn. A reply being written has its HTML parsed off the main
 * thread; a <details> run is not parsed twice; HTML in a quote reads without the quote's marks;
 * text in a table outside its cells, words after a closing tag and a bare <img> are not lost; a
 * <details> keeps its tap as its own; and "Search this chat" opens one hiding a match.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HtmlEdgeRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val fx = StreamFx(mutableLongStateOf(0L), mutableFloatStateOf(1f))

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

    private fun show(streaming: Boolean = false, search: ChatSearchHighlight? = null, markdown: () -> String) {
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings.dummy(),
                LocalNavController provides Navigator(mutableListOf()),
                LocalChatSearch provides search,
                LocalStreamFx provides (if (streaming) fx else null),
                LocalReplyStreaming provides streaming,
            ) {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    MarkdownBlock(content = markdown(), onClickCitation = {})
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    // Parsed off the main thread

    @Test
    fun `the html of the block being written is parsed with the reply, off the main thread`() {
        val shown = parseShown("Intro.\n\n<div>\nFirst words", null, settle = true, MarkdownStreamState(), SettleMemo(), 0L)
        val live = shown.blocks.last()
        assertTrue(live.live)
        assertEquals("div", (live.liveHtml!!.values.single().single() as HtmlElement).name)
        assertTrue(shown.htmlTexts.containsKey("\nFirst words"))
        // A caption is parsed as HtmlTable reads it, trimmed.
        val table = parseShown("Intro.\n\n<table><caption> Scores </caption><tr><td>a</td></tr>", null, settle = true, MarkdownStreamState(), SettleMemo(), 0L)
        assertTrue(table.htmlTexts.containsKey("Scores"))
    }

    @Test
    fun `html being written is not parsed while drawing, tick after tick`() {
        var content by mutableStateOf("Intro.\n\n<div>\nFirst words")
        show(streaming = true) { content }
        compose.onNodeWithText("First words", substring = true, useUnmergedTree = true).assertExists()
        val before = htmlParsesInComposition
        for (more in listOf(" and more", " and more again", " until the end")) {
            compose.runOnIdle { content += more }
            waitForText(more.trim())
        }
        assertEquals("parsed while drawing", 0, htmlParsesInComposition - before)
    }

    @Test
    fun `a details over several blocks is not parsed again by its first block`() {
        val before = htmlParsesInComposition
        show { "<details>\n<summary>Steps</summary>\n\nThe body.\n\n</details>" }
        compose.onNodeWithText("Steps", useUnmergedTree = true).assertExists()
        assertEquals(0, htmlParsesInComposition - before)
    }

    @Test
    fun `a parse that fails leaves read-aloud, find and copy the text as it is`() {
        // Robolectric: the failure is logged.
        val text = "Press <kbd>Ctrl</kbd> to copy."
        assertEquals(text, htmlAsDrawn(text, parse = { error("parser bug") }))
        assertEquals(text, htmlAsDrawn(text, parse = { throw StackOverflowError() }))
        assertEquals("Press Ctrl to copy.", htmlAsDrawn(text))
    }

    // HTML in a quote

    @Test
    fun `a summary in a quote reads without the quote's marks`() {
        show { "> <details>\n> <summary>\n> Quoted title\n> </summary>\n> Body\n> </details>" }
        compose.onNodeWithText("Quoted title", useUnmergedTree = true).assertExists()
    }

    // Nothing lost

    @Test
    fun `text in a table outside its cells is drawn above it`() {
        show { "<table>Note: scores are out of 10.<tr><th>Name</th><th>Score</th></tr><tr><td>Ann</td><td>9</td></tr></table>" }
        compose.onNodeWithText("Note: scores are out of 10.", useUnmergedTree = true).assertExists()
        // The merged tree, as the reply-table test reads cells: the unmerged one holds each cell twice.
        compose.onNodeWithText("Ann").assertExists()
    }

    @Test
    fun `words after the closing tag of a details show outside it`() {
        show { "<details>\n<summary>More</summary>\n\nThe hidden part.</details> And the words after it.\n\nAfter." }
        compose.onNodeWithText("And the words after it.", substring = true, useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("The hidden part.", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `a bare img alone in a block shows as written`() {
        show { "<img>\n\nAfter." }
        compose.onNodeWithText("<img>", useUnmergedTree = true).assertExists()
    }

    // A details' tap, and search

    @Test
    fun `a details drawn where another was does not take its tap`() {
        var content by mutableStateOf("<details>\n<summary>First</summary>\nBody one.\n</details>")
        show { content }
        compose.onNodeWithText("First").performClick()
        settle()
        compose.onNodeWithText("Body one.", useUnmergedTree = true).assertExists()

        compose.runOnIdle { content = "<details>\n<summary>Second</summary>\nBody two.\n</details>" }
        waitForText("Second")
        compose.onAllNodesWithText("Body two.", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `search opens a details whose hidden part has the words, and a tap still shuts it`() {
        show(search = ChatSearchHighlight("forty", Color.Yellow, Color.Black)) {
            "<details>\n<summary>Show answer</summary>\n\nThe answer is forty-two.\n\n</details>\n\nAfter."
        }
        compose.onNodeWithText("The answer is forty-two.", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Show answer").performClick()
        settle()
        compose.onAllNodesWithText("The answer is forty-two.", useUnmergedTree = true).assertCountEquals(0)
    }
}
