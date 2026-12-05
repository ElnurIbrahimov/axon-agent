package me.rerere.rikkahub.ui.components.ai

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Test

/** The composer's keyboard Enter, the editor's counts, and the pickers' short labels. */
class ComposerAndPickersTest {

    @Test
    fun `hardware Enter sends, Shift or Ctrl Enter adds a line, the on-screen keyboard is left alone`() {
        assertEquals(EnterAction.Send, hardwareEnterAction(hardware = true, shift = false, ctrl = false, empty = false))
        assertEquals(EnterAction.Reject, hardwareEnterAction(hardware = true, shift = false, ctrl = false, empty = true))
        assertEquals(EnterAction.NewLine, hardwareEnterAction(hardware = true, shift = true, ctrl = false, empty = false))
        assertEquals(EnterAction.NewLine, hardwareEnterAction(hardware = true, shift = false, ctrl = true, empty = true))
        assertEquals(EnterAction.Default, hardwareEnterAction(hardware = false, shift = false, ctrl = false, empty = false))
    }

    @Test
    fun `the editor counts words and characters`() {
        assertEquals(3 to 15, draftCounts("Hello  world\nok"))
        assertEquals(0 to 0, draftCounts(""))
        // An emoji is one character, not two.
        assertEquals(2 to 3, draftCounts("😀 x"))
    }

    @Test
    fun `thinking levels fill rising bars and name their budget`() {
        assertEquals(0, thinkingBarsFilled(ReasoningLevel.AUTO))
        assertEquals(2, thinkingBarsFilled(ReasoningLevel.MEDIUM))
        assertEquals(5, thinkingBarsFilled(ReasoningLevel.MAX))
        assertEquals("16K", compactTokens(16_000))
        assertEquals("1.5K", compactTokens(1_500))
        assertEquals("800", compactTokens(800))
    }

    @Test
    fun `model rows give the context window in round names`() {
        assertEquals("128K", compactContext(131_072))
        assertEquals("128K", compactContext(128_000))
        assertEquals("32K", compactContext(32_768))
        assertEquals("200K", compactContext(200_000))
        assertEquals("1M", compactContext(1_048_576))
        assertEquals("1M", compactContext(1_000_000))
    }

    @Test
    fun `the last picked models come first, five at most, without repeats`() {
        assertEquals(emptyList<String>(), parseRecentModelIds(null))
        assertEquals("c,a,b", pushRecentModelId(parseRecentModelIds("a,b,c"), "c"))
        assertEquals("f,a,b,c,d", pushRecentModelId(parseRecentModelIds("a,b,c,d,e"), "f"))
    }

    @Test
    fun `a file chip names its type and size`() {
        assertEquals("PDF · 2.1 MB", documentMeta("report.pdf", 2_202_010))
        assertEquals("TXT · 12 KB", documentMeta("notes.txt", 12_000))
        assertEquals("900 B", documentMeta("README", 900))
        assertEquals("CSV", documentMeta("data.csv", null))
    }
}
