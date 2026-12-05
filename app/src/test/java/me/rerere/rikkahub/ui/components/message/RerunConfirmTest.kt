package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.ui.pages.chat.shareSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Re-running a tool that changes things asks first; Share in selection starts from the tapped message. */
class RerunConfirmTest {

    @Test
    fun `a read-only tool re-runs at once, one with effects asks`() {
        assertFalse(rerunNeedsConfirm("get_time_info"))
        assertTrue(rerunNeedsConfirm("browser_click"))
        assertTrue(rerunNeedsConfirm("mcp__some_server__unknown_tool"))
    }

    @Test
    fun `sharing from a message selects only that message`() {
        val tapped = Uuid.random()
        assertEquals(listOf(tapped), shareSelection(tapped))
    }
}
