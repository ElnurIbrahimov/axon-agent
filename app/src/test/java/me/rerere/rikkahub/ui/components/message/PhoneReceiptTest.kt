package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.workflow.model.recordedActionsHash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** U4 - a turn that changed something says what, how well it is known, and what can be replayed. */
class PhoneReceiptTest {

    private var n = 0

    private fun step(name: String, input: String, output: String) = UIMessagePart.Tool(
        toolCallId = "c${n++}",
        toolName = name,
        input = input,
        output = listOf(UIMessagePart.Text(output)),
        approvalState = ToolApprovalState.Approved,
    )

    private val turn = listOf(
        step("read_window_tree", "{}", """{"nodes":"..."}"""),
        step("launch_app", """{"package_name":"com.android.chrome"}""", """{"package":"com.android.chrome","effect":"verified","success":true}"""),
        step("click_node", """{"by":"text","value":"Search","node_id":"3:12"}""", """{"effect":"verified","success":true,"changes":{"added":["[3:40] EditText “Search or type URL”"],"removed":[]}}"""),
        step("set_text", """{"by":"text","value":"Search or type URL","text":"weather"}""", """{"effect":"dispatched","success":true}"""),
        step("tap", """{"x":540,"y":1200}""", """{"effect":"verified","success":true}"""),
        step("click_node", """{"by":"text","value":"Go"}""", """{"effect":"failed","success":false}"""),
    )

    @Test
    fun `only steps with an effect verdict count, in the past tense`() {
        val changed = changedSteps(turn)
        assertEquals(
            listOf(
                "Opened com.android.chrome",
                "Pressed “Search”",
                "Typed “weather”",
                "Tapped the point 540, 1200",
                "Pressed “Go”",
            ),
            changed.map { it.words },
        )
        assertEquals(listOf("verified", "verified", "dispatched", "verified", "failed"), changed.map { it.effect })
        assertEquals(listOf("EditText “Search or type URL”"), changed[1].appeared)
    }

    @Test
    fun `a workflow keeps the steps it can replay by their words`() {
        val actions = replayableActions(turn)
        assertEquals(listOf("launch_app", "click_node", "set_text"), actions.map { it.tool })
        assertTrue("a node id from one screen is dropped", actions[1].args["node_id"] == null)
        val workflow = workflowFromTurn("Steps from today", actions, "a1", 1L)
        assertNotNull(workflow.recordedGrant)
        assertEquals(recordedActionsHash(actions), workflow.recordedGrant!!.actionsHash)
    }

    @Test
    fun `a press by node id is kept by what it pressed`() {
        val pressed = step(
            "click_node",
            """{"node_id":"7:31"}""",
            """{"success":true,"effect":"verified","target":{"text":"Battery","class":"android.widget.TextView","nx":500,"ny":610,"package":"com.android.settings"}}""",
        )
        val unknown = step("click_node", """{"node_id":"7:32"}""", """{"success":true,"effect":"verified"}""")
        val actions = replayableActions(listOf(pressed, unknown))
        assertEquals(1, actions.size)
        val args = actions.single().args
        assertEquals("\"text\"", args["by"].toString())
        assertEquals("\"Battery\"", args["value"].toString())
        assertEquals("\"com.android.settings\"", args["package_name"].toString())
        assertTrue("the node id itself is not saved", args["node_id"] == null)
        assertTrue("the locator rides along", args["locator"] != null)
    }
}
