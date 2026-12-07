package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.room.RoomDaily
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * A room bridged to someone else's Telegram chat, through the real ChatService and GenerationLoop:
 * what a member's request holds when a friend there writes (wave 4 N1/N2 end to end, wave 6).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BridgedRoomScenarioTest {

    private var rig: ChatEngineRig? = null
    private val ownerLookup = TelegramOwnerChat.lookup
    private val owner = 7L
    private val friend = 42L

    @After
    fun tearDown() {
        TelegramOwnerChat.lookup = ownerLookup
        rig?.close()
    }

    private val rex = Assistant(name = "Rex", roomRole = "plans")

    private fun rig(nickname: String = "Sam"): ChatEngineRig =
        ChatEngineRig { s -> s.copy(assistants = s.assistants + rex, displaySetting = s.displaySetting.copy(userNickname = nickname)) }
            .also { rig = it }
            .also { TelegramOwnerChat.lookup = { owner } }

    /** The standup an older build posted, and the host's reply to it. */
    private val standup = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text("Morning standup.\n\nOverdue: Call the dentist about the crown")),
        appOrigin = RoomDaily.STANDUP_ORIGIN,
    )

    /** A work room with Rex, bridged to his chat and the friend's, holding an old standup round. */
    private fun ChatEngineRig.bridgedRoom(): Uuid {
        val id = newChat(listOf(UIMessage.user("plan the week"), UIMessage.assistant("On it."), standup, UIMessage.assistant("Morning! Don't forget the dentist.")))
        drive {
            service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id),
                    roomConfig = c.roomConfig.copy(
                        kind = me.rerere.rikkahub.room.RoomKind.WORK,
                        lastRound = me.rerere.rikkahub.room.RoomRoundRecord(anchorId = standup.id.toString()),
                        standing = me.rerere.rikkahub.room.RoomStanding(open = "Sam, the dentist call is overdue", anchorId = standup.id.toString()),
                    ),
                )
            }
            service.saveConversation(id, service.getConversationFlow(id).value)
            val chats = koin.get<TelegramChatRepository>()
            listOf(owner, friend).forEach { chats.upsert(TelegramChatEntity(chatId = it, conversationId = id.toString(), createdAtMs = 0, lastMessageAtMs = 0)) }
        }
        return id
    }

    /** A two-member work room (Rex joins the host) holding [history], bridged to his chat and the friend's. */
    private fun ChatEngineRig.room(
        history: List<UIMessage>,
        bridged: Boolean = true,
        mode: RoomMode = RoomMode.OPEN_FLOOR,
        configure: (me.rerere.rikkahub.room.RoomConfig) -> me.rerere.rikkahub.room.RoomConfig = { it },
    ): Uuid {
        val id = newChat(history)
        drive {
            service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = mode, roomHostId = c.assistantId, participants = listOf(rex.id),
                    roomConfig = configure(c.roomConfig.copy(kind = me.rerere.rikkahub.room.RoomKind.WORK)),
                )
            }
            service.saveConversation(id, service.getConversationFlow(id).value)
            if (bridged) {
                val chats = koin.get<TelegramChatRepository>()
                listOf(owner, friend).forEach { chats.upsert(TelegramChatEntity(chatId = it, conversationId = id.toString(), createdAtMs = 0, lastMessageAtMs = 0)) }
            }
        }
        return id
    }

    /**
     * The friend sends [text] and one member answers [answer] ([then]: what the members after it
     * say in their own turns); what the model was sent for that round alone.
     */
    private fun ChatEngineRig.friendSays(id: Uuid, text: String, answer: String, name: String = "Ilqar", then: List<String> = emptyList()): String {
        val before = provider.requests.size
        provider.script(MODEL_ID, reply(answer), *then.map { reply(it) }.toTypedArray())
        service.sendMessageForTurn(id, listOf(UIMessagePart.Text(text)), ownerTyped = true, notPresent = true, senderName = name)
        awaitState(id, timeoutMs = 15_000) { c -> c.currentMessages.any { it.toText() == answer } }
        awaitIdle(id, timeoutMs = 15_000)
        return provider.requests.drop(before).filter { it.streamed }.joinToString("\n---\n") { request -> request.messages.joinToString("\n") { it.toText() } }
    }

    /** The friend asks Rex by name; what the model was sent for that round. */
    private fun ChatEngineRig.friendAsks(id: Uuid, name: String): String {
        provider.script(MODEL_ID, reply("Nothing of his to share."), reply("ok"))
        service.sendMessageForTurn(id, listOf(UIMessagePart.Text("@Rex what's on the list today?")), ownerTyped = true, notPresent = true, senderName = name)
        awaitState(id, timeoutMs = 15_000) { c -> c.currentMessages.any { it.toText() == "Nothing of his to share." } }
        awaitIdle(id, timeoutMs = 15_000)
        return provider.requests.filter { it.streamed }.joinToString("\n---\n") { request -> request.messages.joinToString("\n") { it.toText() } }
    }

    /** Wave 4 N1/N2 end to end: the friend's line and cue name the friend, and the old standup stays out. */
    @Test
    fun `a friend's round names the friend and carries no standup`() {
        val rig = rig()
        val id = rig.bridgedRoom()

        val sent = rig.friendAsks(id, "Ilqar")

        assertTrue(sent, sent.contains("<msg from=\"Ilqar\">"))
        assertTrue(sent, sent.contains("Ilqar asked you by name"))
        assertFalse(sent, sent.contains("Sam asked you by name"))
        assertFalse(sent, sent.contains("Morning standup."))
        assertFalse(sent, sent.contains("Don't forget the dentist"))
        assertTrue("the room's own history is still there", sent.contains("plan the week"))
    }

    /** Wave 6 (Important 1): the standing written about the standup is not in the friend's cue. */
    @Test
    fun `a friend's round carries no standing about a standup`() {
        val rig = rig()
        val id = rig.bridgedRoom()

        val sent = rig.friendAsks(id, "Ilqar")

        assertFalse(sent, sent.contains("Where the room stands"))
        assertFalse(sent, sent.contains("dentist"))
    }

    /**
     * Wave 6 (owner label): with no name of his known the room calls him "User"; a friend whose
     * Telegram name is "User" is marked as from Telegram in the cue as in the transcript.
     */
    @Test
    fun `a friend named like his unnamed label is marked in the cue too`() {
        val rig = rig(nickname = "")
        val id = rig.bridgedRoom()

        val sent = rig.friendAsks(id, "User")

        assertTrue(sent, sent.contains("<msg from=\"User (Telegram)\">"))
        assertTrue(sent, sent.contains("User (Telegram) asked you by name"))
    }

    /**
     * A friend's follow-up goes first to the member they were just talking to (the room's router
     * reads it), and the cue still names the friend ("Ilqar asked you"), never him; the host may
     * add its own after it.
     */
    @Test
    fun `a friend's follow-up is still the friend's`() {
        val rig = rig()
        val id = rig.room(listOf(UIMessage.user("plan the week"), UIMessage.assistant("On it.")))
        rig.friendSays(id, "@Rex what's on the list today?", "Nothing much.")
        assertTrue("an @name needs no router", rig.provider.routerPrompts.isEmpty())

        rig.provider.route("""{"to": ["Rex"], "everyone": false, "greeting": false}""")
        val sent = rig.friendSays(id, "and tomorrow?", "Tomorrow is free.", then = listOf("PASS"))

        assertEquals(1, rig.provider.routerPrompts.size)
        assertTrue(sent, sent.contains("Ilqar asked you by name"))
        assertFalse(sent, sent.contains("Sam asked you by name"))
        val answer = rig.service.getConversationFlow(id).value.currentMessages.last { it.toText() == "Tomorrow is free." }
        assertEquals("Rex answered it", rex.id, answer.speakerId)
    }

    /**
     * Wave 8 (C): a compaction's kept tail that starts inside a standup round (the standup itself
     * compacted) still leaves the members' standup replies out of the friend's round.
     */
    @Test
    fun `a kept tail starting inside a standup round carries none of its replies`() {
        val rig = rig()
        val id = rig.room(
            listOf(
                UIMessage.user("plan the week"), UIMessage.assistant("On it."),
                standup, UIMessage.assistant("Morning! Don't forget the dentist."), UIMessage.assistant("And the invoice to Rashad."),
            ),
        )
        rig.drive {
            val nodes = rig.repo.getConversationById(id)!!.messageNodes
            rig.repo.upsertCompaction(
                me.rerere.rikkahub.data.model.ConversationCompaction(
                    conversationId = id, summary = "He planned the week.", tailStartNodeId = nodes[3].id, sourceEndNodeId = nodes[2].id,
                    summaryModelId = Uuid.random(), isAuto = true, sourceTokenEstimate = 100, createdAt = java.time.Instant.now(),
                ),
            )
        }

        val sent = rig.friendSays(id, "@Rex what's on the list today?", "Nothing of his to share.")

        assertFalse(sent, sent.contains("dentist"))
        assertFalse(sent, sent.contains("Rashad"))
    }

    /**
     * Wave 8 (D): the room's last round was a standup, then the friend says "ok". The reply cue
     * quotes the member's last message from before the standup, never its standup reply.
     */
    @Test
    fun `an ok after a standup round quotes nothing from it`() {
        val rig = rig()
        // The host's own messages carry its id, as a member's replies do.
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = rig.room(
            listOf(
                UIMessage.user("plan the week"), UIMessage.assistant("On it. Which day suits you?").copy(speakerId = host),
                standup, UIMessage.assistant("Morning! Want a reminder about the dentist?").copy(speakerId = host),
            ),
        )

        val sent = rig.friendSays(id, "ok", "Noted.")

        assertTrue(sent, sent.contains("Which day suits you?"))
        assertFalse(sent, sent.contains("dentist"))
    }

    /**
     * Wave 8 (B): an old build wrote a standing about a standup (S1) and built the next one (S2) on
     * it. Whatever round S2 is anchored to, someone else's turn shows no standing at all.
     */
    @Test
    fun `a standing carried on from a standup never reaches the friend`() {
        val rig = rig()
        val his = UIMessage.user("plan the week")
        val id = rig.room(listOf(UIMessage.user("earlier"), UIMessage.assistant("ok"), standup, UIMessage.assistant("Morning!"), his, UIMessage.assistant("On it."))) { config ->
            config.copy(
                lastRound = me.rerere.rikkahub.room.RoomRoundRecord(anchorId = his.id.toString()),
                standing = me.rerere.rikkahub.room.RoomStanding(open = "Sam, the dentist call is overdue", anchorId = his.id.toString()),
            )
        }

        val sent = rig.friendSays(id, "@Rex what's on the list today?", "Nothing of his to share.")

        assertFalse(sent, sent.contains("Where the room stands"))
        assertFalse(sent, sent.contains("dentist"))
    }

    /** Wave 8 (ruling 3): his own room keeps standup context, so Compress on a room of only standups works. */
    @Test
    fun `his own room made only of standups compresses`() {
        val rig = rig()
        val second = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Morning standup.")), appOrigin = RoomDaily.STANDUP_ORIGIN)
        val id = rig.room(listOf(standup, UIMessage.assistant("Morning!"), second, UIMessage.assistant("Morning again!")), bridged = false)
        rig.provider.script(MODEL_ID, reply("He had standups."))

        val result = rig.drive(timeoutMs = 15_000) { rig.service.compressConversation(id, rig.service.getConversationFlow(id).value, "", 1_000, keepRecentMessages = 1) }

        assertTrue(result.exceptionOrNull().toString(), result.isSuccess)
        assertTrue(rig.drive { rig.repo.getCompaction(id) } != null)
    }

    /** Wave 8 (ruling 4): Compress on a bridged room of only standups skips the summary instead of failing. */
    @Test
    fun `a bridged room made only of standups compresses without failing`() {
        val rig = rig()
        val second = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Morning standup.")), appOrigin = RoomDaily.STANDUP_ORIGIN)
        val id = rig.room(listOf(standup, UIMessage.assistant("Morning!"), second, UIMessage.assistant("Morning again!")))

        val result = rig.drive(timeoutMs = 15_000) { rig.service.compressConversation(id, rig.service.getConversationFlow(id).value, "", 1_000, keepRecentMessages = 1) }

        assertTrue(result.exceptionOrNull().toString(), result.isSuccess)
        assertTrue("nothing to summarise, so nothing stored", rig.drive { rig.repo.getCompaction(id) } == null)
    }

    /**
     * W8-1: a room saved to take turns (not everyone at once) answers through the same in-turn
     * round as any room; the friend's request still carries no standup round.
     */
    @Test
    fun `a friend's turn in a room taking turns carries no standup`() {
        val rig = rig()
        val id = rig.room(
            listOf(UIMessage.user("plan the week"), UIMessage.assistant("On it."), standup, UIMessage.assistant("Morning! Don't forget the dentist.")),
            mode = RoomMode.MENTION,
        ) { config -> config.copy(parallel = false) }

        val sent = rig.friendSays(id, "@Rex what's on the list today?", "Nothing of his to share.")

        assertTrue(sent, sent.contains("plan the week"))
        assertFalse(sent, sent.contains("Morning standup."))
        assertFalse(sent, sent.contains("dentist"))
    }

    /** W8-1: Regenerate of a member's reply in a bridged room sends no standup round either. */
    @Test
    fun `regenerating a member's reply carries no standup`() {
        val rig = rig()
        val r1 = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Nothing much.")), speakerId = rex.id)
        val id = rig.room(
            listOf(
                UIMessage.user("plan the week"), UIMessage.assistant("On it."),
                standup, UIMessage.assistant("Morning! Don't forget the dentist."),
                UIMessage.user("@Rex what's on the list today?"), r1,
            ),
        )
        val before = rig.provider.requests.size
        rig.provider.script(MODEL_ID, reply("Still nothing."))

        rig.service.regenerateAtMessage(id, r1)
        rig.awaitState(id, timeoutMs = 15_000) { c -> c.currentMessages.any { it.toText() == "Still nothing." } }
        rig.awaitIdle(id, timeoutMs = 15_000)
        val sent = rig.provider.requests.drop(before).filter { it.streamed }.joinToString("\n---\n") { request -> request.messages.joinToString("\n") { it.toText() } }

        assertTrue(sent, sent.contains("plan the week"))
        assertFalse(sent, sent.contains("Morning standup."))
        assertFalse(sent, sent.contains("dentist"))
    }
}
