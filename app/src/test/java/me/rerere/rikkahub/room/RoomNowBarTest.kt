package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/** Rooms on the Now Bar: one update naming who is answering, drawn from presence. */
class RoomNowBarTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val roster = listOf(marianne, rex, juno)
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")

    private fun presence(vararg members: Pair<Uuid, MemberPresence>) = RoomPresence(members = members.toMap(), phase = RoundPhase.WAVE)

    @Test
    fun `the room's update names everyone at work, in roster order`() {
        val now = presence(
            juno to MemberPresence(MemberState.WRITING),
            marianne to MemberPresence(MemberState.DONE),
            rex to MemberPresence(MemberState.THINKING),
        )
        val answering = RoomNowBar.answering(now, roster, current = null)
        assertEquals(listOf(rex, juno), answering)
        assertEquals("Rex, Juno", RoomNowBar.names(answering, names))
    }

    @Test
    fun `the member whose words just arrived counts even before presence caught up`() {
        val now = presence(rex to MemberPresence(MemberState.QUEUED))
        assertEquals(listOf(rex), RoomNowBar.answering(now, roster, current = rex))
    }

    @Test
    fun `more than three names fold`() {
        val ids = List(4) { Uuid.random() }
        val many = ids.mapIndexed { i, id -> id to "A$i" }.toMap()
        assertEquals("A0, A1, A2…", RoomNowBar.names(ids, many))
        assertEquals("", RoomNowBar.names(listOf(Uuid.random()), names))
    }

    @Test
    fun `the stage says the most telling thing anyone is doing`() {
        val tool = presence(rex to MemberPresence(MemberState.TOOL, toolName = "search_web"), juno to MemberPresence(MemberState.WRITING))
        assertEquals(RoomNowBar.Stage.TOOL, RoomNowBar.stage(tool, listOf(rex, juno)))
        assertEquals("search_web", RoomNowBar.toolName(tool, listOf(rex, juno)))
        val writing = presence(rex to MemberPresence(MemberState.THINKING), juno to MemberPresence(MemberState.WRITING))
        assertEquals(RoomNowBar.Stage.WRITING, RoomNowBar.stage(writing, listOf(rex, juno)))
        assertNull(RoomNowBar.toolName(writing, listOf(rex, juno)))
        assertEquals(RoomNowBar.Stage.THINKING, RoomNowBar.stage(presence(rex to MemberPresence(MemberState.THINKING)), listOf(rex)))
    }
}
