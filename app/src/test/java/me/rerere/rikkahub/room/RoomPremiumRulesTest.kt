package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.ai.completion.findRoomMention
import me.rerere.rikkahub.ui.components.room.RoomThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The pure rules behind the room's premium UI: threads, mention links, multi-word @ completion. */
class RoomPremiumRulesTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val names = mapOf(marianne to "Marianne", rex to "Rex")
    private val members = listOf(marianne, rex)

    private fun owner(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun reply(speaker: Uuid, text: String, askedBy: Uuid? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = speaker,
        annotations = askedBy?.let { listOf(UIMessageAnnotation.RoomTurn(reason = "handoff", addressedBy = it.toString())) }.orEmpty(),
    )

    // ---- threads ----

    /** [count] hand-off replies in a row after Marianne's opening, Rex and Marianne taking turns. */
    private fun sideTalk(count: Int): List<UIMessage> =
        listOf(reply(marianne, "@Rex can you check prices?")) + (1..count).map { i ->
            if (i % 2 == 1) reply(rex, "Rex $i", askedBy = marianne) else reply(marianne, "Marianne $i", askedBy = rex)
        }

    @Test
    fun `side talk folds only past four messages - four stay open, five fold keeping the outcome`() {
        assertFalse(RoomThread.folds(RoomThread.FOLD_AFTER))
        assertTrue(RoomThread.folds(RoomThread.FOLD_AFTER + 1))
        assertEquals(4, RoomThread.FOLD_AFTER)

        val four = RoomThread.decorate(sideTalk(4), liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = emptySet())
        assertTrue("four stay open, with no fold row", four.none { it.folded || it.foldHeader != null })
        assertEquals("each still shows who asked", marianne, four[1].askedBy)

        val messages = listOf(owner("plan the weekend")) + sideTalk(5)
        val decor = RoomThread.decorate(messages, liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = emptySet())
        assertNull(decor[1].foldHeader)
        val fold = decor[2].foldHeader
        assertNotNull(fold)
        assertEquals(5, fold!!.count)
        assertEquals(setOf(marianne, rex), fold.members.toSet())
        assertTrue((2..5).all { decor[it].folded })
        assertFalse("the last message is the outcome", decor[6].folded)
        assertEquals(marianne, decor[2].askedBy)
    }

    @Test
    fun `a push back and the lead's comeback always stay visible`() {
        val pushBack = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("The Alfama is loud at night.")),
            speakerId = rex,
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = "chime", addressedBy = marianne.toString())),
        )
        val comeback = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Fair point, Rex — but the Memmo has double glazing.")),
            speakerId = marianne,
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = "comeback", addressedBy = rex.toString())),
        )
        val messages = listOf(owner("Where in Lisbon?"), reply(marianne, "Try the Memmo Alfama."), pushBack, comeback)
        val decor = RoomThread.decorate(messages, liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = emptySet())
        assertTrue(decor.none { it.folded || it.foldHeader != null })
        assertEquals("the comeback answers Rex", rex, decor[3].askedBy)
    }

    @Test
    fun `side talk stays open while the round runs or once opened`() {
        val messages = sideTalk(5)
        assertTrue(RoomThread.decorate(messages, liveFrom = -1, liveIds = emptySet(), opened = emptySet()).none { it.folded })
        assertTrue(RoomThread.decorate(messages, liveFrom = Int.MAX_VALUE, liveIds = setOf(messages[2].id), opened = emptySet()).none { it.folded })
        assertTrue(RoomThread.decorate(messages, liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = setOf(messages[1].id)).none { it.folded })
        assertTrue("closed once the round is over", RoomThread.decorate(messages, liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = emptySet()).any { it.folded })
    }

    @Test
    fun `a new round leaves earlier side talk folded`() {
        val messages = sideTalk(5) + listOf(owner("next question"), reply(rex, "thinking"))
        val decor = RoomThread.decorate(messages, liveFrom = 6, liveIds = emptySet(), opened = emptySet())
        assertTrue(decor[1].folded)
        assertFalse(decor[1].foldHeader!!.live)
    }

    @Test
    fun `side talk waiting on an approval never folds`() {
        val pending = reply(rex, "", askedBy = marianne).copy(
            parts = listOf(UIMessagePart.Tool(toolCallId = "t1", toolName = "send_sms", input = "{}", approvalState = me.rerere.ai.ui.ToolApprovalState.Pending)),
        )
        val messages = sideTalk(5).toMutableList().also { it[1] = pending }
        val decor = RoomThread.decorate(messages, liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = emptySet())
        assertTrue(decor[1].foldHeader!!.pinned)
        assertTrue(decor.none { it.folded })
    }

    @Test
    fun `a single hand-off gets a connector but never folds`() {
        val messages = listOf(reply(marianne, "@Rex?"), reply(rex, "yes", askedBy = marianne), owner("thanks"))
        val decor = RoomThread.decorate(messages, liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = emptySet())
        assertEquals(marianne, decor[1].askedBy)
        assertTrue(decor.none { it.folded || it.foldHeader != null })
    }

    // ---- mention links ----

    @Test
    fun `mentions of members become coloured links, code and strangers stay text`() {
        val ink = 0xFF336699.toInt()
        val out = RoomText.linkifyMentions("Ask @Rex, not @Bob. `@Rex` is code.", members, names) { ink }
        assertEquals("Ask [@Rex](axon-agent:$rex/ff336699), not @Bob. `@Rex` is code.", out)
        assertEquals(ink, RoomText.mentionColour("axon-agent:$rex/ff336699"))
        assertNull(RoomText.mentionColour("https://example.com"))
        assertEquals("no mentions here", RoomText.linkifyMentions("no mentions here", members, names) { ink })
        listOf("Done!@Rex", "see https://medium.com/@Rex/post", "~~~\n@Rex\n~~~", "```\n@Rex still streaming").forEach {
            assertEquals(it, it, RoomText.linkifyMentions(it, members, names) { ink })
        }
    }

    @Test
    fun `picking a recipient replaces every leading mention`() {
        assertEquals("@Marianne can you check?", RoomText.readdress("@rex, can you check?", members, names, "Marianne"))
        assertEquals("@Rex hi", RoomText.readdress("@Marianne @Rex hi", members, names, "Rex"))
        assertEquals("hi @Rex later", RoomText.readdress("@all hi @Rex later", members, names, null))
        assertEquals("@Rex ", RoomText.readdress("", members, names, "Rex"))
    }

    // ---- multi-word @ completion ----

    @Test
    fun `a name with a space keeps completing past the space`() {
        val text = "hi @Writer B"
        val mention = findRoomMention(text, text.length, listOf("Writer Bot", "Rex"))
        assertEquals("Writer B", mention?.query)
        assertEquals(3, mention?.range?.start)
        assertNull("a finished name needs no popup", findRoomMention("@Writer Bot", 11, listOf("Writer Bot")))
        assertNull("mid-word @ is not a mention", findRoomMention("mail@Writer B", 13, listOf("Writer Bot")))
        assertNull("no member starts with it", findRoomMention("@Zed q", 6, listOf("Writer Bot")))
    }
}
