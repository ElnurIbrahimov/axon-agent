package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.tools.local.MATCH_CONTAINS
import me.rerere.rikkahub.data.ai.tools.local.MATCH_IGNORE_CASE
import me.rerere.rikkahub.data.ai.tools.local.NodeFeatures
import me.rerere.rikkahub.data.ai.tools.local.NodeLocator
import me.rerere.rikkahub.data.ai.tools.local.bestByLocator
import me.rerere.rikkahub.data.ai.tools.local.locatorOf
import me.rerere.rikkahub.data.ai.tools.local.refindAnswer
import me.rerere.rikkahub.data.ai.tools.local.refindPrompt
import me.rerere.rikkahub.data.ai.tools.local.selectorMatches
import me.rerere.rikkahub.workflow.execution.refindCandidates
import me.rerere.rikkahub.workflow.record.RecordedWorkflowCompiler
import me.rerere.rikkahub.workflow.record.ScreenRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P3 - a saved tap still finds its element after the app moved or renamed it. */
class NodeLocatorTest {

    private val saved = NodeLocator(text = "Send", viewId = "com.app:id/send", className = "android.widget.Button", nx = 900, ny = 950, row = "Message to Kamran")

    @Test
    fun `the renamed button with the same id and place is found, a far lookalike is not`() {
        val renamed = NodeFeatures("Send message", null, "com.app:id/send", "android.widget.Button", 880, 940)
        val other = NodeFeatures("Settings", null, "com.app:id/settings", "android.widget.Button", 100, 80)
        assertEquals("renamed" to true, bestByLocator(saved, listOf("renamed" to renamed, "other" to other))?.let { it.first to (it.second >= 4) })
        assertNull("nothing close enough", bestByLocator(saved, listOf("other" to other)))
        val twin = NodeFeatures("Send", null, null, "android.widget.Button", 500, 500)
        assertNull("two equal fits are a coin toss", bestByLocator(NodeLocator(text = "Send"), listOf("a" to twin, "b" to twin)))
    }

    @Test
    fun `selectors can match a part or ignore case`() {
        assertTrue(selectorMatches("Send message", "send", MATCH_CONTAINS))
        assertTrue(selectorMatches(" SEND ", "send", MATCH_IGNORE_CASE))
        assertFalse(selectorMatches("Send message", "send", null))
        assertTrue(selectorMatches("Send", "Send", null))
    }

    @Test
    fun `a re-find shows the step and the screen, and only an offered id is taken`() {
        val prompt = refindPrompt(saved, "text", "Send", listOf("12:4" to "Send message (Button)", "12:9" to "Settings (Button)"))
        assertTrue(prompt.contains("\"Send\" (text)"))
        assertTrue(prompt.contains("in a row reading \"Message to Kamran\""))
        assertTrue(prompt.contains("12:4: Send message (Button)"))
        assertEquals("12:4", refindAnswer("The node is 12:4.", setOf("12:4", "12:9")))
        assertNull(refindAnswer("NONE", setOf("12:4")))
        assertNull(refindAnswer("99:1", setOf("12:4")))
    }

    @Test
    fun `the tree answer becomes labelled candidates`() {
        val tree = """{"nodes":[{"node_id":"3:1","text":"Send","class":"android.widget.Button","clickable":true},
            {"node_id":"3:2","class":"android.view.View","clickable":true},
            {"node_id":"3:5","content_description":"Back","clickable":false}]}"""
        assertEquals(listOf("3:1" to "Send (Button)", "3:5" to "Back [not clickable]"), refindCandidates(tree))
        assertTrue(refindCandidates("not json").isEmpty())
    }

    @Test
    fun `a recorded click keeps its locator in the saved step`() {
        val compiled = RecordedWorkflowCompiler.compile(
            listOf(ScreenRecorder.RecordedEvent(kind = ScreenRecorder.KIND_CLICK, packageName = "com.app", by = "text", value = "Send", locator = saved)),
            name = "w",
            authoringAssistantId = null,
        )
        val args = compiled.definition!!.actions.single { it.tool == "click_node" }.args
        assertEquals(saved, locatorOf(args["locator"]!!.jsonObject))
    }
}
