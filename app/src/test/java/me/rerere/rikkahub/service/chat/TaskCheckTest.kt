package me.rerere.rikkahub.service.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StepUsage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** E6 - a reply that did things gets a second look; one that only talked does not. */
class TaskCheckTest {

    private fun call(name: String, input: String, output: String) = UIMessagePart.Tool(
        toolCallId = name,
        toolName = name,
        input = input,
        output = listOf(UIMessagePart.Text(output)),
        approvalState = ToolApprovalState.Approved,
    )

    private fun reply(vararg parts: UIMessagePart, steps: Int = 1) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts.toList(),
        stepUsages = List(steps) { StepUsage(1, 0, 1) },
    )

    @Test
    fun `a reply that acted is checked against each call's verdict, secrets masked`() {
        val prompt = taskCheckPrompt(
            "Turn off Wi-Fi and Bluetooth",
            reply(
                call("set_wifi", """{"enabled":false}""", """{"effect":"verified","success":true}"""),
                call("ssh_exec", """{"host":"pi","password":"hunter2","command":"ls"}""", """{"effect":"failed","error":"timeout"}"""),
                UIMessagePart.Text("Done: Wi-Fi and Bluetooth are off."),
            ),
        )
        assertNotNull(prompt)
        assertTrue(prompt!!, prompt.contains("- set_wifi {\"enabled\":false} -> verified"))
        assertTrue(prompt, prompt.contains("-> failed; error: timeout"))
        assertFalse("secrets never go to the checker", prompt.contains("hunter2"))
        assertTrue(prompt.contains("Done: Wi-Fi and Bluetooth are off."))
    }

    @Test
    fun `a reply that only read or talked is not checked, nor one checked already`() {
        assertNull(taskCheckPrompt("What time is it?", reply(call("get_time_info", "{}", """{"time":"10:00"}"""), UIMessagePart.Text("10:00"))))
        assertNotNull(
            "many steps are checked even without a verdict",
            taskCheckPrompt("Research it", reply(UIMessagePart.Text("Here it is."), steps = TASK_CHECK_MIN_STEPS)),
        )
        val checked = reply(
            call("set_wifi", "{}", """{"effect":"verified"}"""),
            UIMessagePart.Text("Done."),
            UIMessagePart.Text("**Check:** fine", metadata = TASK_CHECK_METADATA),
        )
        assertNull(taskCheckPrompt("Turn off Wi-Fi", checked))
    }

    @Test
    fun `a failed command behind its provenance header reads as failed, with its exit code`() {
        // Shell and file results open with "[untrusted ... content from ...]"; the checker used to
        // parse that line as the envelope, so a failed command read as "done" and went unchecked.
        val annotated = me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.annotate(
            "termux_run_command",
            listOf(UIMessagePart.Text("""{"success":true,"exit_code":1,"stdout":"","effect":"failed"}""")),
        ).filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(annotated.startsWith("[untrusted "))
        val prompt = taskCheckPrompt(
            "Back up my notes",
            reply(
                call("termux_run_command", """{"command":"cp -r notes /sdcard/bk"}""", annotated),
                UIMessagePart.Text("Done, your notes are backed up."),
            ),
        )
        assertNotNull("a failed command is worth a check", prompt)
        assertTrue(prompt!!, prompt.contains("- termux_run_command {\"command\":\"cp -r notes /sdcard/bk\"} -> failed; exit 1"))
        assertTrue(prompt.contains("Name each failed step"))
    }

    @Test
    fun `NONE says nothing, anything else is one short line`() {
        assertNull(taskCheckFinding("NONE"))
        assertNull(taskCheckFinding("  none.  "))
        assertNull(taskCheckFinding(""))
        assertEquals(
            "Bluetooth was not turned off: that step failed.",
            taskCheckFinding("\"Bluetooth was not turned off:\n that step failed.\""),
        )
    }
}
