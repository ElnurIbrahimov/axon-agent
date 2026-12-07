package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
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
}
