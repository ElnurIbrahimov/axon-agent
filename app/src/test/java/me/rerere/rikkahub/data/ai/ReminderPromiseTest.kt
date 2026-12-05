package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M7g - a reply that promises a reminder and set none gets a Schedule it chip. */
class ReminderPromiseTest {

    @Test
    fun `a promise with no reminder tool is caught, in three languages`() {
        assertTrue(promisesReminderWithoutOne(UIMessage.assistant("Sure, I'll remind you on Friday at 9.")))
        assertTrue(promisesReminderWithoutOne(UIMessage.assistant("Cümə günü xatırladacağam.")))
        assertTrue(promisesReminderWithoutOne(UIMessage.assistant("Хорошо, напомню завтра утром.")))
        assertFalse(promisesReminderWithoutOne(UIMessage.assistant("Do you want me to set a reminder?")))
        assertFalse(promisesReminderWithoutOne(UIMessage.user("I'll remind you on Friday")))
    }

    @Test
    fun `a reply that scheduled the reminder is left alone`() {
        val kept = UIMessage.assistant("Done, I'll remind you on Friday.").let {
            it.copy(parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "schedule_job", input = "{}")) + it.parts)
        }
        assertFalse(promisesReminderWithoutOne(kept))
    }

    @Test
    fun `a promise whose only reminder call failed or was refused is still unkept`() {
        // Fix round 1, I1: "I'll remind you at 6:30" next to a set_alarm that answered an error (or
        // that he denied) set nothing, so the chip must still offer to schedule it.
        fun withCall(tool: UIMessagePart.Tool) = UIMessage.assistant("I'll remind you at 6:30.").let {
            it.copy(parts = listOf(tool) + it.parts)
        }
        val failed = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = "set_alarm",
            input = "{}",
            output = listOf(UIMessagePart.Text("""{"error":"alarm_needs_app_open","detail":"x"}""")),
        )
        assertTrue(promisesReminderWithoutOne(withCall(failed)))
        val denied = UIMessagePart.Tool(
            toolCallId = "c2",
            toolName = "set_alarm",
            input = "{}",
            approvalState = me.rerere.ai.ui.ToolApprovalState.Denied("no"),
        )
        assertTrue(promisesReminderWithoutOne(withCall(denied)))
        val asked = failed.copy(output = listOf(UIMessagePart.Text("""{"action":"set_alarm","effect":"dispatched","success":true}""")))
        assertFalse("an alarm the clock app was asked for counts", promisesReminderWithoutOne(withCall(asked)))
    }
}
