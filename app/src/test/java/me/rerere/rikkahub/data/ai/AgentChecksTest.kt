package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The agent notices screen actions that change nothing, and looks once before it says done. */
class AgentChecksTest {

    private fun call(name: String, output: String) = UIMessagePart.Tool(
        toolCallId = name + output.hashCode(),
        toolName = name,
        input = "{}",
        output = listOf(UIMessagePart.Text(output)),
    )

    private val tapNoChange = call("tap", """{"success":true,"after":{"screen_changed":false},"effect":"dispatched"}""")
    private val tapChanged = call("tap", """{"success":true,"after":{"screen_changed":true},"effect":"verified"}""")
    private val search = call("search_web", """{"results":[]}""")

    @Test
    fun `screen actions that changed nothing are counted, a change ends the streak`() {
        assertEquals(2, unchangedScreenActions(listOf(tapNoChange, search, tapNoChange)))
        assertNull(unchangedScreenActions(listOf(tapNoChange, tapChanged)))
        assertEquals(0, unchangedScreenActions(listOf(search)))
        assertEquals(false, screenChangedOf(tapNoChange))
        assertNull(screenChangedOf(search))
    }

    @Test
    fun `an unconfirmed last screen action asks for one look`() {
        fun reply(vararg parts: UIMessagePart) = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList()))
        assertTrue(needsVerification(reply(tapNoChange, UIMessagePart.Text("Done, I sent it."))))
        assertFalse(needsVerification(reply(tapChanged, UIMessagePart.Text("Done."))))
        assertFalse("not a screen action", needsVerification(reply(search, UIMessagePart.Text("Here you go."))))
        assertFalse(needsVerification(reply(UIMessagePart.Text("Hi"))))
    }

    @Test
    fun `the streak counts the unchanged actions after the last change`() {
        val streak = screenActionStreak(listOf(tapNoChange, tapChanged, tapNoChange, tapNoChange))
        assertTrue(streak.changed)
        assertEquals(2, streak.trailingUnchanged)
    }
}
