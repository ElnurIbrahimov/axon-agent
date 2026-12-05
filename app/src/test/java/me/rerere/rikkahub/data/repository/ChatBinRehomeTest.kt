package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/** A chat restored from "Recently deleted" after its assistant, members or folder went still shows up somewhere. */
class ChatBinRehomeTest {

    private val aura = Uuid.random()
    private val nova = Uuid.random()
    private val gone = Uuid.random()
    private val current = Uuid.random()
    private val folder = Uuid.random()

    @Test
    fun `a chat whose assistant was deleted goes to the current one`() {
        val chat = Conversation(assistantId = gone, messageNodes = emptyList())

        val back = rehomeRestoredChat(chat, assistants = setOf(aura, current), fallbackAssistant = current, folders = emptySet())

        assertEquals(current, back.assistantId)
    }

    @Test
    fun `a room keeps only the members that still exist`() {
        val room = Conversation(
            assistantId = gone, messageNodes = emptyList(),
            participants = listOf(gone, aura, nova), roomHostId = aura, roomMode = RoomMode.MENTION,
        )

        val back = rehomeRestoredChat(room, assistants = setOf(aura, nova, current), fallbackAssistant = current, folders = emptySet())

        assertEquals(listOf(aura, nova), back.participants)
        assertEquals(aura, back.roomHostId)
        assertEquals("the host owns it now", aura, back.assistantId)
        assertEquals(RoomMode.MENTION, back.roomMode)
    }

    @Test
    fun `a room with no members left becomes a one-to-one chat`() {
        val room = Conversation(
            assistantId = gone, messageNodes = emptyList(),
            participants = listOf(gone), roomHostId = gone, roomMode = RoomMode.MENTION,
        )

        val back = rehomeRestoredChat(room, assistants = setOf(current), fallbackAssistant = current, folders = emptySet())

        assertEquals(current, back.assistantId)
        assertEquals(emptyList<Uuid>(), back.participants)
        assertNull(back.roomHostId)
        assertEquals(RoomMode.NONE, back.roomMode)
    }

    @Test
    fun `a missing folder becomes no folder and a kept one stays`() {
        val chat = Conversation(assistantId = aura, messageNodes = emptyList(), folderId = folder)

        assertNull(rehomeRestoredChat(chat, setOf(aura), current, folders = emptySet()).folderId)
        assertEquals(folder, rehomeRestoredChat(chat, setOf(aura), current, folders = setOf(folder)).folderId)
    }
}
