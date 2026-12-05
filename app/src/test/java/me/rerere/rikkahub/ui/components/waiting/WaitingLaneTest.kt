package me.rerere.rikkahub.ui.components.waiting

import kotlinx.serialization.json.Json
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.message.tools.CardSentence
import me.rerere.rikkahub.ui.components.message.tools.approvalSentence
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** U1 - the lane answers in place only when the whole call is on the card. */
class WaitingLaneTest {

    private fun inLane(name: String, input: String, ready: Boolean = true): Boolean {
        val tool = UIMessagePart.Tool(toolCallId = "c1", toolName = name, input = input, approvalState = ToolApprovalState.Pending)
        return canApproveInLane(tool, CardSentence(approvalSentence(name, Json.parseToJsonElement(input)), ready))
    }

    @Test
    fun `a calendar card is not answered in place until the event is read`() {
        // Fix round 2, N2: until the calendar read is done the card shows only the event id.
        val update = """{"event_id":12,"title":"Dentist (moved)"}"""
        assertFalse(inLane("calendar_update_event", update, ready = false))
        assertTrue(inLane("calendar_update_event", update, ready = true))
    }

    @Test
    fun `a short screen step or app launch is answered in place`() {
        assertTrue(inLane("tap", """{"x":540,"y":1200}"""))
        assertTrue(inLane("launch_app", """{"package_name":"com.android.chrome"}"""))
    }

    @Test
    fun `a call whose words leave something out opens the chat`() {
        assertFalse("the file's content", inLane("write_text_file", """{"path":"/sdcard/a.txt","content":"x"}"""))
        assertFalse("the job's prompt", inLane("schedule_job", """{"name":"Daily","prompt":"x"}"""))
        assertFalse("a long argument", inLane("mcp__notes__create", """{"title":"${"a".repeat(80)}"}"""))
        assertFalse("too many arguments", inLane("mcp__notes__create", """{"a":"1","b":"2","c":"3","d":"4"}"""))
        assertFalse("a nested argument", inLane("mcp__notes__create", """{"tags":["a"]}"""))
        assertFalse("a workflow's steps", inLane("workflow_create", """{"name":"x"}"""))
    }

    @Test
    fun `a Telegram send to a named chat opens the chat`() {
        // Its sentence is not complete, and the shade never answers a send (NO_ALWAYS_ALLOW) either.
        assertFalse("chat_id set", inLane("telegram_send_message", """{"text":"hi","chat_id":123456}"""))
    }
}
