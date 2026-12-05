package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.decodeParticipants
import me.rerere.rikkahub.data.repository.decodeRoomHostId
import me.rerere.rikkahub.data.repository.decodeRoomMode
import me.rerere.rikkahub.data.repository.encodeParticipants
import me.rerere.rikkahub.data.repository.encodeRoomHostId
import me.rerere.rikkahub.data.repository.encodeRoomMode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/rooms (P1) - persistence edges for the three room columns and the per-message speaker tag.
 *
 * P1 changes no behaviour, so the tests that matter are the ones about OLD data: a pre-rooms row
 * must decode as a plain 1:1 chat, and a corrupt value must not make a conversation unopenable.
 */
class RoomPersistenceTest {

    private val a = Uuid.parse("11111111-1111-1111-1111-111111111111")
    private val b = Uuid.parse("22222222-2222-2222-2222-222222222222")

    @Test
    fun `participants round-trip and empty stays empty`() {
        assertEquals("[]", encodeParticipants(emptyList()))
        assertEquals(emptyList<Uuid>(), decodeParticipants("[]"))
        assertEquals(emptyList<Uuid>(), decodeParticipants(""))

        val encoded = encodeParticipants(listOf(a, b))
        assertEquals(listOf(a, b), decodeParticipants(encoded))
    }

    @Test
    fun `a corrupt participants value degrades to a 1-1 chat instead of throwing`() {
        // A half-written row, a downgraded row, or hand-edited JSON must not brick the chat.
        assertEquals(emptyList<Uuid>(), decodeParticipants("not json"))
        assertEquals(emptyList<Uuid>(), decodeParticipants("{\"x\":1}"))
        assertEquals(emptyList<Uuid>(), decodeParticipants("[\"not-a-uuid\"]"))
        // A good id next to a bad one keeps the good one.
        assertEquals(listOf(a), decodeParticipants("[\"$a\",\"nope\"]"))
    }

    @Test
    fun `room mode round-trips through its wire value and unknown values are NONE`() {
        RoomMode.entries.forEach { mode ->
            assertEquals(mode, decodeRoomMode(encodeRoomMode(mode)))
        }
        assertEquals(RoomMode.NONE, decodeRoomMode(""))
        assertEquals(RoomMode.NONE, decodeRoomMode("banana"))
        // Never the ordinal: a reorder must not rewrite stored rooms.
        assertEquals("mention", RoomMode.MENTION.wire)
        assertTrue(RoomMode.entries.none { it.wire == "1" })
    }

    @Test
    fun `room host id round-trips and blank means the conversation own assistant`() {
        assertEquals("", encodeRoomHostId(null))
        assertNull(decodeRoomHostId(""))
        assertEquals(a, decodeRoomHostId(encodeRoomHostId(a)))
        assertNull("malformed host id must not throw", decodeRoomHostId("nope"))
    }

    @Test
    fun `a message survives JSON with its speaker tag`() {
        val spoken = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("handing off")),
            speakerId = b,
        )
        val decoded = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(spoken))
        assertEquals(b, decoded.speakerId)
        assertTrue(decoded.toText().contains("handing off"))
    }

    @Test
    fun `a pre-rooms message decodes with no speaker, and an unknown key is tolerated`() {
        val legacy = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("old turn")),
        )
        val legacyJson = JsonInstant.encodeToString(legacy)
            // simulate a row written before this field existed
            .replace(",\"speakerId\":null", "")
            .replace("\"speakerId\":null,", "")
        assertTrue("the fixture must not carry the key", !legacyJson.contains("speakerId"))

        val decoded = JsonInstant.decodeFromString<UIMessage>(legacyJson)
        assertNull("an old row is the conversation's own assistant", decoded.speakerId)

        val withFutureKey = legacyJson.dropLast(1) + ",\"someFutureField\":123}"
        val tolerant = JsonInstant.decodeFromString<UIMessage>(withFutureKey)
        assertEquals(MessageRole.ASSISTANT, tolerant.role)
    }

    @Test
    fun `null speaker on a normal assistant turn is what 1-1 chats keep producing`() {
        val plain = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("hi")))
        assertNull(plain.speakerId)
    }

    // ---- wiring pins -------------------------------------------------------------------
    // The three facts below are plumbing a refactor can drop in silence: the turn loses its
    // speaker, the request stops being projected, or a retry re-enters as the host. None of
    // them is reachable from a JVM test (they live inside a 5k-line service coroutine), so they
    // are pinned at the source.

    private fun chatServiceSource(): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (java.io.File(dir, "settings.gradle.kts").exists()) break
            dir = dir.parentFile
        }
        val root = dir ?: error("repo root not found")
        return java.io.File(
            root,
            "app/src/main/java/me/rerere/rikkahub/service/ChatService.kt",
        ).readText().replace("\r\n", "\n")
    }

    @Test
    fun `a room turn is projected and tagged, and a retry stays the same member`() {
        val source = chatServiceSource()
        // audit/2026-10-29 2.4 - this pin used to require `messages = projectedMessages,`,
        // which is the wiring that corrupted the transcript: the projected list was both the
        // request and the list written back through the positional updateCurrentMessages.
        assertTrue(
            "the request must be built from the stored history, projected only on the wire",
            source.contains("messages = messagesForGeneration,"),
        )
        assertTrue(
            "the per-speaker view must travel as a specification",
            source.contains("me.rerere.rikkahub.room.buildRoomPromptContext("),
        )
        assertTrue(
            "the produced turn must carry its speaker",
            source.contains("message.copy(speakerId = turnSpeaker)"),
        )
        // context-limit retry, failover retry, reflection retry
        assertTrue(
            "every retry must forward the speaker",
            source.split("speakerAssistantId = speakerAssistantId").size - 1 >= 3,
        )
    }
}
