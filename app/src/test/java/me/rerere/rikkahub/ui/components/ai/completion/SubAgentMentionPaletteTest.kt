package me.rerere.rikkahub.ui.components.ai.completion

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team - the `@` palette over the current assistant's teammates in a 1:1 chat. `@Name` is
 * his consent for that teammate's run, so the inserted mention must end at a boundary, names with
 * spaces must complete whole, and a teammate he turned off is not offered.
 */
class SubAgentMentionPaletteTest {

    private val roster = listOf(
        SubAgentProfile(name = "Scout", description = "Web research with sources"),
        SubAgentProfile(name = "Writer Bot", description = "Drafts and edits"),
        SubAgentProfile(name = "Quant", enabled = false),
        SubAgentProfile(name = "Sceptic"),
    )

    @Test
    fun `a bare @ lists the enabled team in roster order, with what each is good at`() {
        val items = SubAgentMentionPalette.items(SubAgentMentionPalette.candidatesOf(roster), "")
        assertEquals(listOf("Scout", "Writer Bot", "Sceptic"), items.map { it.label })
        assertEquals("Web research with sources", items.first().detail)
        assertTrue(items[0].sortScore > items[1].sortScore)
    }

    @Test
    fun `a name that starts with the fragment outranks one that only contains it`() {
        val items = SubAgentMentionPalette.items(SubAgentMentionPalette.candidatesOf(roster), "sc")
        assertEquals(setOf("Scout", "Sceptic"), items.map { it.label }.toSet())
        val bot = SubAgentMentionPalette.items(SubAgentMentionPalette.candidatesOf(roster), "bot").single()
        assertTrue(items.all { it.sortScore > bot.sortScore })
        assertTrue("a match outranks the chats palette (800-ish)", bot.sortScore > 800)
    }

    @Test
    fun `an inserted mention ends with a space so the parser sees a boundary`() {
        val item = SubAgentMentionPalette.items(SubAgentMentionPalette.candidatesOf(roster), "scou").single()
        assertEquals("@Scout ", item.insertText)
    }

    @Test
    fun `a name with a space completes whole`() = runBlocking {
        val provider = subAgentMentionProvider(Assistant(subAgents = roster), inRoom = false)
        assertNotNull(provider)
        val text = "ask @Writer B"
        val list = provider!!.complete(ChatCompletionContext(text, androidx.compose.ui.text.TextRange(text.length)))
        assertEquals(listOf("@Writer Bot "), list!!.items.map { it.insertText })
        assertEquals(4, list.replacementRange.min)
    }

    @Test
    fun `no palette in a room, or without anyone to mention`() {
        assertNull(subAgentMentionProvider(Assistant(subAgents = roster), inRoom = true))
        assertNull(subAgentMentionProvider(Assistant(), inRoom = false))
        assertNull(subAgentMentionProvider(Assistant(subAgents = listOf(SubAgentProfile(name = "Off", enabled = false))), inRoom = false))
    }
}
