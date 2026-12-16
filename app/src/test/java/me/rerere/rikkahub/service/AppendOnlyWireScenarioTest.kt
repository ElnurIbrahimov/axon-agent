package me.rerere.rikkahub.service

import android.app.Application
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.SentContext
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum
import me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat
import me.rerere.rikkahub.data.companion.CompanionPreferences
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.loadedSettings
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A cloud 1:1 chat's request only grows: each request starts with the whole request before it,
 * byte for byte, on every provider's wire. The per-turn `<context>` block used to ride only the
 * newest user message, so the previous one lost it on the next turn: every provider re-read the
 * previous turn uncached, and Claude refused the thinking written after it ("bound to a
 * different conversation"). Each user message now keeps the block it was sent with.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppendOnlyWireScenarioTest {

    private var rig: ChatEngineRig? = null
    private var chatId: Uuid? = null

    @After
    fun tearDown() {
        chatId?.let(ConversationSystemAddendum::clear)
        rig?.close()
    }

    // Every turn writes the continuity record: an in-memory store, made before the engine is used.
    private fun rig(tools: List<Tool> = emptyList()) =
        ChatEngineRig(tools, configure = { it.copy(enablePlanningPass = false) }).also { rig = it; it.companionInMemory() }

    private val http = OkHttpClient()

    /** The messages part of each provider's own request JSON for [messages]. */
    private val mappers: Map<String, (List<UIMessage>) -> JsonArray> = mapOf(
        "chat completions" to { messages: List<UIMessage> ->
            val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
                "buildMessages",
                List::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                List::class.java,
            )
            method.isAccessible = true
            method.invoke(ChatCompletionsAPI(http, KeyRoulette.default()), messages, true, false, true, listOf(Modality.TEXT)) as JsonArray
        },
        "responses" to { messages: List<UIMessage> -> ResponseAPI(http).buildMessages(messages) },
        "claude" to { messages: List<UIMessage> ->
            val method = ClaudeProvider::class.java.getDeclaredMethod(
                "buildMessages",
                List::class.java,
                Boolean::class.javaPrimitiveType,
                ClaudePromptCacheTtl::class.java,
            )
            method.isAccessible = true
            method.invoke(ClaudeProvider(http), messages, false, ClaudePromptCacheTtl.FIVE_MINUTES) as JsonArray
        },
        "google" to { messages: List<UIMessage> ->
            val method = GoogleProvider::class.java.getDeclaredMethod("buildContents", List::class.java)
            method.isAccessible = true
            method.invoke(GoogleProvider(http), messages) as JsonArray
        },
    )

    /** [later] starts with all of [earlier], byte for byte, and adds to it, on every provider's wire. */
    private fun assertAppendsTo(earlier: List<UIMessage>, later: List<UIMessage>) {
        mappers.forEach { (name, mapper) ->
            val before = mapper(earlier)
            val after = mapper(later)
            assertTrue("$name: the later request adds to the earlier one", after.size > before.size)
            assertEquals(
                "$name: the later request starts with the whole earlier one",
                before.toString(),
                JsonArray(after.take(before.size)).toString(),
            )
        }
    }

    private fun ChatEngineRig.chatRequests() = provider.requests.filter { it.streamed }.map { it.messages }

    private fun List<UIMessage>.sentText(question: String) =
        last { it.role == MessageRole.USER && !it.isSynthetic && it.toText().endsWith(question) }.toText()

    @Test
    fun `a second turn sends the first turn's whole request unchanged`() {
        val rig = rig()
        rig.provider.script(MODEL_ID, reply("Answer one"), reply("Answer two"))
        val id = rig.newChat().also { chatId = it }

        // The per-turn block differs between the turns, as memories, recent chats or a note do.
        ConversationSystemAddendum.set(id, "Context for turn one")
        rig.send(id, "first question")
        rig.awaitIdle(id)
        ConversationSystemAddendum.set(id, "Context for turn two")
        rig.send(id, "second question")
        rig.awaitIdle(id)

        val requests = rig.chatRequests()
        assertEquals(2, requests.size)
        val (turn1, turn2) = requests
        assertTrue("turn one carries its block", turn1.sentText("first question").contains("Context for turn one"))
        assertTrue(
            "the first question keeps the block it was sent with",
            turn2.sentText("first question").contains("Context for turn one"),
        )
        val second = turn2.sentText("second question")
        assertTrue("the new question carries what changed", second.contains("Context for turn two"))
        assertFalse("and not what the first block already said", second.contains("Today is"))
        assertAppendsTo(turn1, turn2)

        // Stored as data on the message, never as a part the chat would show or index.
        val saved = rig.persisted(id)!!.currentMessages
        val first = saved.first { it.role == MessageRole.USER && it.toText() == "first question" }
        assertTrue("the chat's base", first.sentContext?.base == true)
        assertTrue(first.sentContext?.text.orEmpty().contains("Context for turn one"))
        assertTrue(first.parts.none { (it as? UIMessagePart.Text)?.text?.contains("<context>") == true })
        val later = saved.first { it.role == MessageRole.USER && it.toText() == "second question" }.sentContext
        assertEquals("a delta", false, later?.base)
        assertTrue(later?.text.orEmpty().contains("Context for turn two"))
        assertTrue(saved.filter { it.role == MessageRole.ASSISTANT }.all { it.sentContext == null })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private fun List<UIMessage>.occurrences(text: String): Int =
        joinToString("\n") { it.toText() }.windowed(text.length).count { it == text }

    @Test
    fun `over many turns the request carries the block once and only grows by the turns`() {
        val rig = rig()
        // He has talked with his assistant before: the continuity note is ready, and its counts
        // move after every turn below.
        val assistantId = rig.drive { loadedSettings(rig.settings.settingsFlow).getCurrentAssistant().id.toString() }
        rig.drive { rig.koin.get<CompanionPreferences>().recordTurn(assistantId, "an earlier chat") }
        rig.provider.script(MODEL_ID, reply("Answer 1"), reply("Answer 2"), reply("Answer 3"), reply("Answer 4"))
        val id = rig.newChat().also { chatId = it }
        ConversationSystemAddendum.set(id, "Standing note for this chat")

        for (turn in 1..4) {
            rig.send(id, "question $turn")
            rig.awaitIdle(id)
        }

        val requests = rig.chatRequests()
        assertEquals(4, requests.size)
        requests.zipWithNext().forEach { (before, after) -> assertAppendsTo(before, after) }
        // Every earlier block used to be the whole block again: four notes and four dates by now.
        assertEquals(1, requests.last().occurrences("Standing note for this chat"))
        assertEquals(1, requests.last().occurrences("Today is"))
        // The continuity note rides the chat's base only: a newer count never sends the notes again.
        assertEquals(1, requests.last().occurrences("## Continuity"))
    }

    @Test
    fun `when the message limit trims the base away the first message left carries a new one`() {
        val rig = ChatEngineRig(
            configure = { s ->
                s.copy(enablePlanningPass = false, assistants = s.assistants.map { it.copy(contextMessageLimit = 4) })
            },
        ).also { this.rig = it; it.companionInMemory() }
        rig.provider.script(MODEL_ID, reply("Answer 1"), reply("Answer 2"), reply("Answer 3"))
        val id = rig.newChat().also { chatId = it }
        ConversationSystemAddendum.set(id, "Standing note for this chat")

        for (turn in 1..3) {
            rig.send(id, "question $turn")
            rig.awaitIdle(id)
        }

        // Turn 3 sends [question 2, Answer 2, question 3]: question 1 and its base are gone.
        val last = rig.chatRequests().last()
        assertFalse(last.any { it.toText().endsWith("question 1") })
        val rebased = last.sentText("question 2")
        assertTrue(rebased, rebased.contains("Standing note for this chat"))
        assertTrue(rebased, rebased.contains("Today is"))
        assertEquals("the note once, on the new base", 1, last.occurrences("Standing note for this chat"))
        assertEquals(1, last.occurrences("Today is"))
        val saved = rig.persisted(id)!!.currentMessages
        assertTrue(saved.first { it.toText() == "question 2" }.sentContext?.base == true)
    }

    @Test
    fun `planning steps ride only the turn they were made for and are never stored`() {
        // Planning on (the default): a task-shaped first message gets a draft plan from the model.
        val rig = ChatEngineRig().also { this.rig = it; it.companionInMemory() }
        val task = "Look up the weather in Baku and in Paris for the weekend and then write me a short comparison of the two"
        rig.provider.script(MODEL_ID, reply("1. Check Baku\n2. Check Paris\n3. Compare them"), reply("Answer 1"), reply("Answer 2"))
        val id = rig.newChat().also { chatId = it }

        rig.send(id, task)
        rig.awaitIdle(id)
        rig.send(id, "thanks")
        rig.awaitIdle(id)

        val requests = rig.chatRequests()
        assertEquals(2, requests.size)
        val planned = requests[0].last { it.role == MessageRole.USER && !it.isSynthetic }
        assertTrue(planned.toText(), planned.toText().contains("Draft plan"))
        val resent = requests[1].first { it.role == MessageRole.USER && !it.isSynthetic }
        assertFalse(resent.toText(), resent.toText().contains("Draft plan"))
        assertEquals("the message goes out as before, only the plan part is gone", planned.parts.dropLast(1), resent.parts)
        val stored = rig.persisted(id)!!.currentMessages.first { it.role == MessageRole.USER }
        assertFalse(stored.sentContext?.text.orEmpty().contains("Draft plan"))
    }

    @Test
    fun `a turn resumed after an approval sends its message with the block it first went out with`() {
        val tool = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val rig = rig(listOf(tool))
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("done"))
        val id = rig.newChat().also { chatId = it }

        ConversationSystemAddendum.set(id, "Context before the approval")
        rig.send(id, "send it")
        rig.awaitState(id) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
        }
        // A fresh block would say something else by the time he approves.
        ConversationSystemAddendum.set(id, "Context after the approval")
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.contains("done") == true }
        rig.awaitIdle(id)

        val requests = rig.chatRequests()
        assertEquals(2, requests.size)
        val (proposed, resumed) = requests
        val resent = resumed.sentText("send it")
        assertTrue(resent, resent.contains("Context before the approval"))
        assertFalse(resent, resent.contains("Context after the approval"))
        assertAppendsTo(proposed, resumed)
        assertNull(rig.persisted(id)!!.currentMessages.last().sentContext)
    }

    @Test
    fun `a chat someone else talks in never gets his earlier blocks back`() {
        // His block carries his memories and continuity note: a chat bound to someone else's
        // Telegram chat must not send them again, even on his own earlier message.
        val ownerLookup = TelegramOwnerChat.lookup
        try {
            val rig = rig()
            TelegramOwnerChat.lookup = { 7L }
            val his = UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("where is it?")),
                sentContext = SentContext("Memories: the spare key is under the blue pot", base = true),
            )
            val answer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("I will check.")))
            val id = rig.newChat(listOf(his, answer)).also { chatId = it }
            rig.drive {
                rig.koin.get<TelegramChatRepository>().upsert(
                    TelegramChatEntity(chatId = 42L, conversationId = id.toString(), createdAtMs = 0, lastMessageAtMs = 0),
                )
            }
            rig.provider.script(MODEL_ID, reply("ok"))
            rig.send(id, "and the key?")
            rig.awaitIdle(id)

            val sent = rig.chatRequests().first().joinToString("\n") { it.toText() }
            assertTrue(sent, sent.contains("where is it?"))
            assertFalse(sent, sent.contains("blue pot"))
        } finally {
            TelegramOwnerChat.lookup = ownerLookup
        }
    }
}
