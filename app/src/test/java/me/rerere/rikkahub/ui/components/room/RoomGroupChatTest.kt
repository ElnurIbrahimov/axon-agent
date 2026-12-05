package me.rerere.rikkahub.ui.components.room

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.ui.components.room.RoomRun.FOLLOWS
import me.rerere.rikkahub.ui.components.room.RoomRun.HEAD
import me.rerere.rikkahub.ui.components.room.RoomRun.NONE
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** A room reads as a group chat: a face and a name once per run, and the room's own name on top. */
class RoomGroupChatTest {

    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    private fun at(speaker: Uuid, minute: Int, second: Int = 0) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("x")),
        speakerId = speaker,
        createdAt = LocalDateTime(2026, 11, 25, 10, minute, second),
    )

    private fun runs(messages: List<UIMessage>, between: Map<Int, RoomBetween> = emptyMap()) =
        messages.mapIndexed { index, message ->
            roomRunOf(messages.getOrNull(index - 1), message, between[index] ?: RoomBetween())
        }

    @Test
    fun `a member's face and name show once per run of its messages`() {
        val messages = listOf(
            UIMessage.user("Where should we go?"),
            at(rex, 0),
            at(rex, 1),
            at(juno, 1, 30),
            at(rex, 2),
            at(rex, 9),
        )
        assertEquals(
            "the owner shows none; Rex's two messages are one run; after Juno, and seven minutes on, new runs",
            listOf(NONE, HEAD, FOLLOWS, HEAD, HEAD, HEAD),
            runs(messages),
        )
    }

    @Test
    fun `a pass shows no face and the message after it opens a run`() {
        assertEquals(listOf(HEAD, NONE, HEAD), runs(listOf(at(rex, 0), RoomPass.marker(rex), at(rex, 1))))
    }

    @Test
    fun `anything shown between two messages opens a new run`() {
        val messages = listOf(at(rex, 0), at(rex, 1))
        assertEquals(listOf(HEAD, FOLLOWS), runs(messages))
        listOf(
            "a fold row" to RoomBetween(foldRow = true),
            "a folded message above" to RoomBetween(previousFolded = true),
            "a date line" to RoomBetween(dateLine = true),
            "the new-replies line" to RoomBetween(newReplies = true),
            "a vote's tally under the message above" to RoomBetween(cardUnderPrevious = true),
        ).forEach { (what, between) ->
            assertEquals(what, listOf(HEAD, HEAD), runs(messages, mapOf(1 to between)))
        }
    }

    @Test
    fun `on a phone the top bar shows fewer, smaller faces and keeps who and what over the seconds`() {
        val phone = roomTopBarFit(members = 6, width = 230.dp)
        assertEquals("a 360dp phone's slot: two faces, then +4", 2, phone.faces)
        assertEquals(24.dp, phone.faceSize)
        assertFalse("the line keeps \"Penny · Searching the web\", not the seconds", phone.seconds)

        assertEquals("a wider phone: three", 3, roomTopBarFit(members = 6, width = 252.dp).faces)
        assertEquals("never more faces than members", 2, roomTopBarFit(members = 2, width = 252.dp).faces)

        val tablet = roomTopBarFit(members = 6, width = 600.dp)
        assertEquals(4, tablet.faces)
        assertEquals(28.dp, tablet.faceSize)
        assertTrue("room to spare: the seconds stay", tablet.seconds)
        assertTrue("two faces on a big phone leave room for the seconds", roomTopBarFit(members = 2, width = 300.dp).seconds)
    }

    @Test
    fun `the room is called by its title, else what it is for, else who is in it`() {
        val names = listOf("Mason", "Vera")
        assertEquals("Gabala trip", roomTitle("Gabala trip", "Sparring pair", names, ", "))
        assertEquals("Sparring pair", roomTitle("  ", " Sparring pair ", names, ", "))
        assertEquals("never \"New chat\"", "Mason, Vera", roomTitle("", "", names, ", "))
    }

    @Test
    fun `at rest the line under the name says who is in it, or what it is for when the title says something else`() {
        val names = listOf("Mason", "Vera")
        assertEquals("the purpose is the title already", "Mason, Vera", roomIdleLine("", "Sparring pair", names, ", "))
        assertEquals("Sparring pair", roomIdleLine("Gabala trip", "Sparring pair", names, ", "))
        assertEquals("Mason, Vera", roomIdleLine("Gabala trip", "", names, ", "))
    }
}
