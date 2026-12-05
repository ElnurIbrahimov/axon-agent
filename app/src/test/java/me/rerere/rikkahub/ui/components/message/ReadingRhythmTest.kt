package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.ui.components.richtext.isNumericColumn
import me.rerere.rikkahub.ui.pages.chat.turnGap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Replies read in turns, older messages show their buttons on a tap, long prompts fold. */
class ReadingRhythmTest {

    @Test
    fun `a reply sits close under its question and a new turn stands off`() {
        assertEquals(0.dp, turnGap(previous = null, current = MessageRole.USER))
        assertEquals(12.dp, turnGap(previous = MessageRole.USER, current = MessageRole.ASSISTANT))
        assertEquals(28.dp, turnGap(previous = MessageRole.ASSISTANT, current = MessageRole.USER))
    }

    @Test
    fun `older messages show their buttons only when tapped, or with versions`() {
        assertTrue(actionRowVisible(lastMessage = true, loading = false, empty = false, branchesExist = false, revealed = false))
        assertFalse(actionRowVisible(lastMessage = true, loading = true, empty = false, branchesExist = false, revealed = false))
        assertFalse(actionRowVisible(lastMessage = false, loading = false, empty = false, branchesExist = false, revealed = false))
        assertTrue(actionRowVisible(lastMessage = false, loading = false, empty = false, branchesExist = false, revealed = true))
        assertTrue(actionRowVisible(lastMessage = false, loading = false, empty = false, branchesExist = true, revealed = false))
    }

    @Test
    fun `a long prompt folds to ten lines, a short one shows whole`() {
        assertEquals(200, collapsedHeightPx(fullPx = 200, thresholdPx = 288, collapsedPx = 240, expanded = false))
        assertEquals(240, collapsedHeightPx(fullPx = 1000, thresholdPx = 288, collapsedPx = 240, expanded = false))
        assertEquals(1000, collapsedHeightPx(fullPx = 1000, thresholdPx = 288, collapsedPx = 240, expanded = true))
    }

    @Test
    fun `number columns read right-aligned`() {
        assertTrue(isNumericColumn(listOf("1,200", "  34.5 ", "", "-7%", "\$12")))
        assertFalse(isNumericColumn(listOf("12", "apples")))
        assertFalse(isNumericColumn(listOf("", " ")))
    }
}
