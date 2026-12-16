package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/rooms P4 - the `@` palette over a room's members.
 *
 * The completion is the easy half of mentions; the parser (P3) is what decides who actually
 * wakes. These tests pin the two places they have to agree: the inserted text must END at a
 * boundary the parser accepts, and the `everyone` alias must exist or nobody finds it.
 */
class RoomMentionPaletteTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val writerBot = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    private val members = listOf(
        RoomMentionCandidate(host, "Aura"),
        RoomMentionCandidate(coder, "Coder"),
        RoomMentionCandidate(writerBot, "Writer Bot"),
    )

    @Test
    fun `a blank query lists the roster in roster order plus everyone`() {
        val items = RoomMentionPalette.items(members, "")
        assertEquals(listOf("Aura", "Coder", "Writer Bot", "@everyone"), items.map { it.label })
        assertTrue("the host is first because it is the common case", items.first().sortScore > items[1].sortScore)
    }

    @Test
    fun `an inserted mention ends with a space so the parser sees a boundary`() {
        val item = RoomMentionPalette.items(members, "cod").single()
        assertEquals("@Coder ", item.insertText)
        assertTrue("a mention glued to the next word never parses", item.insertText.endsWith(" "))
    }

    @Test
    fun `names match case-insensitively on any fragment`() {
        assertEquals(listOf("Coder"), RoomMentionPalette.items(members, "OD").map { it.label })
        assertEquals(listOf("Writer Bot"), RoomMentionPalette.items(members, "bot").map { it.label })
    }

    @Test
    fun `a multi-word name is inserted whole`() {
        // The parser handles spaces in names; the composer must not truncate at the space.
        assertEquals("@Writer Bot ", RoomMentionPalette.items(members, "writer").single().insertText)
    }

    @Test
    fun `a typed fragment outranks the conversation palette`() {
        // Conversations score ~800 for a query; members must win so a room suggests people.
        assertTrue(RoomMentionPalette.items(members, "aur").single().sortScore > 800)
    }

    @Test
    fun `everyone is offered while it still matches the fragment`() {
        assertEquals(
            listOf("@everyone"),
            RoomMentionPalette.items(members, "every").map { it.label },
        )
        assertTrue(RoomMentionPalette.items(members, "zzz").isEmpty())
    }

    @Test
    fun `a member with no name is skipped`() {
        val items = RoomMentionPalette.items(members + RoomMentionCandidate(coder, "  "), "")
        assertEquals(listOf("Aura", "Coder", "Writer Bot", "@everyone"), items.map { it.label })
    }

    // ---- where the palette is offered ----

    private val sam = Assistant(name = "Sam")
    private val dana = Assistant(name = "Dana Lee")

    @Test
    fun `in a room a bare @ suggests its members and everyone`() = runBlocking {
        val provider = roomMentionProvider(inRoom = true, members = listOf(sam, dana))
        assertNotNull(provider)
        val list = provider!!.complete(ChatCompletionContext("@", TextRange(1)))
        assertEquals(listOf("Sam", "Dana Lee", "@everyone"), list!!.items.map { it.label })
        assertEquals(listOf(sam.id, dana.id, null), list.items.map { it.agentId })
    }

    @Test
    fun `a member's two-word name completes whole from the room palette`() = runBlocking {
        val provider = roomMentionProvider(inRoom = true, members = listOf(sam, dana))!!
        val text = "ask @Dana L"
        val list = provider.complete(ChatCompletionContext(text, TextRange(text.length)))
        assertEquals(listOf("@Dana Lee "), list!!.items.map { it.insertText })
        assertEquals(4, list.replacementRange.min)
    }

    @Test
    fun `no member palette outside a room, or in a room with nobody to name`() {
        assertNull(roomMentionProvider(inRoom = false, members = listOf(sam, dana)))
        assertNull(roomMentionProvider(inRoom = true, members = emptyList()))
    }

    // ---- a 1:1 chat with a lead: its crew (B7c, was the sub-agent palette) ----

    private val crew = listOf(
        SubAgentProfile(name = "Scout", description = "Web research with sources", linkedAssistantId = Uuid.random()),
        SubAgentProfile(name = "Writer Bot", description = "Drafts and edits"),
        SubAgentProfile(name = "Quant", enabled = false),
        SubAgentProfile(name = "Sceptic"),
        SubAgentProfile(name = "a@b"),
    )

    @Test
    fun `in a 1-1 chat a bare @ lists the crew he left on, in roster order, with what each is good at and no everyone`() = runBlocking {
        val provider = roomMentionProvider(inRoom = false, members = emptyList(), seats = crew)
        assertNotNull(provider)
        val list = provider!!.complete(ChatCompletionContext("@", TextRange(1)))!!
        assertEquals(listOf("Scout", "Writer Bot", "Sceptic"), list.items.map { it.label })
        assertEquals("Web research with sources", list.items.first().detail)
        assertEquals("the crew member, not the seat", crew.first().linkedAssistantId, list.items.first().agentId)
        assertTrue(list.items[0].sortScore > list.items[1].sortScore)
    }

    @Test
    fun `a crew member's two-word name completes whole in a 1-1 chat and ends at a boundary`() = runBlocking {
        val provider = roomMentionProvider(inRoom = false, members = emptyList(), seats = crew)!!
        val text = "ask @Writer B"
        val list = provider.complete(ChatCompletionContext(text, TextRange(text.length)))!!
        assertEquals(listOf("@Writer Bot "), list.items.map { it.insertText })
        assertEquals(4, list.replacementRange.min)
        assertTrue("a match outranks the chats palette (800-ish)", list.items.single().sortScore > 800)
    }

    @Test
    fun `a 1-1 chat with no crew to name has no palette, and a crew chat keeps everyone`() {
        assertNull(roomMentionProvider(inRoom = false, members = emptyList(), seats = emptyList()))
        assertNull(roomMentionProvider(inRoom = false, members = emptyList(), seats = listOf(SubAgentProfile(name = "Off", enabled = false))))
        assertTrue(RoomMentionPalette.items(members, "", everyone = true).any { it.label == "@everyone" })
        assertTrue(RoomMentionPalette.items(members, "", everyone = false).none { it.label == "@everyone" })
    }

    @Test
    fun `in a 1-1 a bare @ lists the crew above recent chats, and a name starting with the fragment comes first`() {
        val seats = listOf(SubAgentProfile(name = "Bosco"), SubAgentProfile(name = "Scout"), SubAgentProfile(name = "Sceptic"))
        val bare = RoomMentionPalette.items(RoomMentionPalette.candidatesOf(seats), "", everyone = false)
        assertTrue("above the chats palette's bare list (8 and down)", bare.all { it.sortScore > 60 })
        val typed = RoomMentionPalette.items(RoomMentionPalette.candidatesOf(seats), "sc", everyone = false)
        val bosco = typed.single { it.label == "Bosco" }
        assertTrue("prefix before contains", typed.filter { it.label != "Bosco" }.all { it.sortScore > bosco.sortScore })
        assertTrue("both outrank the chats palette (800-ish)", bosco.sortScore > 800)
    }
}

