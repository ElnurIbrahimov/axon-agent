package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A step's screen calls were all checked against the screen the model saw, then run one after
 * another: a failed first call did not stop the rest, and a tap that became "Send" after an
 * earlier call typed the text was pressed without the hold card.
 */
class ScreenStepChecksTest {

    private fun out(text: String) = listOf(UIMessagePart.Text(text))

    @Test
    fun `a failed screen call stops the rest of the step`() {
        assertTrue(screenActionFailed("click_node", out("""{"error":"stale_node_id"}""")))
        assertTrue(screenActionFailed("tap", out("""{"success":false,"reason":"gesture_cancelled_or_timeout"}""")))
        assertTrue(screenActionFailed("set_text", out("""{"success":false,"effect":"failed"}""")))
        assertFalse(screenActionFailed("tap", out("""{"success":true,"effect":"verified"}""")))
        // Calls that do not act on the screen never count.
        assertFalse(screenActionFailed("search_web", out("""{"error":"timeout"}""")))
        assertTrue(SCREEN_STEP_SKIPPED.contains("\"error\""))
    }

    @Test
    fun `a call that now lands on Send is refused instead of pressed`() {
        val send = SensitiveTargets.Target(Kind.SEND, "Send", "org.telegram.messenger")
        val refusal = sensitiveRecheckRefusal(approved = null, now = send)!!
        assertEquals("\"needs_approval_now\"", refusal["error"].toString())
        assertNull(sensitiveRecheckRefusal(approved = null, now = null))
    }

    @Test
    fun `an approved button must still be the same one`() {
        val send = SensitiveTargets.Target(Kind.SEND, "Send", "com.whatsapp")
        assertNull(sensitiveRecheckRefusal(approved = send, now = send))
        assertEquals("\"target_changed\"", sensitiveRecheckRefusal(send, now = null)!!["error"].toString())
        val unknown = SensitiveTargets.Target(Kind.UNREADABLE, SensitiveTargets.NO_ANSWER_LABEL, "shop.example")
        assertNull("his Allow covered more than a harmless button", sensitiveRecheckRefusal(unknown, now = null))
        assertNull("the page still does not answer", sensitiveRecheckRefusal(unknown, unknown))
        assertEquals("\"target_changed\"", sensitiveRecheckRefusal(unknown, SensitiveTargets.Target(Kind.PAY, "Pay", "shop.example"))!!["error"].toString())
        val other = SensitiveTargets.Target(Kind.DELETE, "Delete", "com.whatsapp")
        assertEquals("\"target_changed\"", sensitiveRecheckRefusal(send, other)!!["error"].toString())
    }
}
