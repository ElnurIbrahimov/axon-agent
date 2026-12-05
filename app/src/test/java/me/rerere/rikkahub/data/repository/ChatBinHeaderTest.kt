package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomVoice
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

/** The header a binned chat is restored under: what the delete writes is what Restore reads back. */
class ChatBinHeaderTest {

    private val host = Uuid.random()
    private val nova = Uuid.random()

    private fun row(id: Uuid, json: String) = ChatBinEntity(
        conversationId = id.toString(), assistantId = host.toString(), assistantName = "Aura", title = "Weekend plan",
        messageCount = 3, conversationJson = json, fileUrls = "[]", deletedAt = 1L, reason = ChatBinReason.DELETED.wire,
    )

    @Test
    fun `a room header comes back with its folder, settings, members and host`() {
        val room = Conversation(
            id = Uuid.random(),
            assistantId = host,
            title = "Weekend plan",
            messageNodes = emptyList(),
            isPinned = true,
            createAt = Instant.ofEpochMilli(1_700_000_000_000L),
            updateAt = Instant.ofEpochMilli(1_700_000_360_000L),
            customSystemPrompt = "Keep it short.",
            chatModelId = Uuid.random(),
            workspaceCwd = "/sdcard/trips",
            folderId = Uuid.random(),
            memoryEnabled = false,
            wallpaper = "gradient",
            participants = listOf(host, nova),
            roomMode = RoomMode.MENTION,
            roomHostId = host,
            roomConfig = RoomConfig(
                voices = mapOf(nova.toString() to RoomVoice.NAMED_ONLY),
                models = mapOf(host.toString() to "model-1"),
                purpose = "Plan the weekend",
                kind = RoomKind.WORK,
                dailyCapUsd = 2.5,
            ),
        )

        val back = decodeBinHeader(row(room.id, encodeBinHeader(room)))

        assertEquals(room, back)
    }

    @Test
    fun `an unreadable header still restores under its title`() {
        val id = Uuid.random()

        val back = decodeBinHeader(row(id, "{not json"))

        assertEquals(id, back.id)
        assertEquals(host, back.assistantId)
        assertEquals("Weekend plan", back.title)
        assertEquals(emptyList<Any>(), back.messageNodes)
    }

    @Test
    fun `the header takes the id of the entry it is filed under`() {
        // An older entry moved aside under a fresh id keeps its old id inside the JSON.
        val chat = Conversation(assistantId = host, title = "Weekend plan", messageNodes = emptyList())
        val movedTo = Uuid.random()

        assertEquals(movedTo, decodeBinHeader(row(movedTo, encodeBinHeader(chat))).id)
    }
}
