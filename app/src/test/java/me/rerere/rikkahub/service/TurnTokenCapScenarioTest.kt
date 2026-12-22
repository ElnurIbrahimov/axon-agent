package me.rerere.rikkahub.service

import android.app.Application
import kotlin.uuid.Uuid
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The assistant's hard token cap counts what the turn builds on, also where those tokens are not in
 * the messages the turn sends: a regenerate counts the chat up to the answer it replaces and nothing
 * after it, a summed-up chat counts what was folded away, and a reply carried on after an approval
 * counts what it cost before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnTokenCapScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val summaries = Model(modelId = "rig-compress", displayName = "Summaries")

    private fun newRig(cap: Int, tools: List<Tool> = emptyList(), more: (Settings) -> Settings = { it }) = ChatEngineRig(tools) { s ->
        more(s.copy(enablePlanningPass = false, assistants = s.assistants.map { it.copy(tokenBudgetHardCap = cap) }))
    }.also { rig = it }

    private fun usage(total: Int) = TokenUsage(promptTokens = total - 10, completionTokens = 10, totalTokens = total)

    private fun answer(text: String, total: Int) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), usage = usage(total))

    /** Asks for a new version of the second answer, in a chat whose first answer cost [before] and whose last cost [after]. */
    private fun regenerateSecond(rig: ChatEngineRig, before: Int, after: Int): Uuid {
        val old = answer("the old answer", total = 50)
        val id = rig.newChat(
            listOf(
                UIMessage.user("question one"),
                answer("answer one", total = before),
                UIMessage.user("question two"),
                old,
                UIMessage.user("question three"),
                answer("answer three", total = after),
            ),
        )
        // Held open as the chat screen holds it: an idle session is dropped from memory.
        rig.service.getOrCreateSession(id).acquire()
        rig.service.regenerateAtMessage(id, old)
        rig.awaitIdle(id, timeoutMs = 10_000)
        return id
    }

    @Test
    fun `a regenerate does not count what comes after the answer it replaces`() {
        val rig = newRig(cap = 1_000)
        rig.provider.script(MODEL_ID, reply("a fresh answer", usage = usage(60)))

        val id = regenerateSecond(rig, before = 900, after = 5_000)

        val shown = rig.persisted(id)!!.currentMessages
        assertEquals(listOf("question one", "answer one", "question two", "a fresh answer"), shown.map { it.toText() })
        assertNull(shown.last().stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a regenerate counts the chat before the answer it replaces`() {
        val rig = newRig(cap = 1_000)

        val id = regenerateSecond(rig, before = 1_200, after = 10)

        assertEquals("nothing was sent", 0, rig.provider.requests.size)
        assertEquals("the reply says why", "token_budget", rig.persisted(id)!!.currentMessages.last().stopReason)
        assertTrue(rig.service.errors.value.none { it.conversationId == id })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `what a summary folded away still counts`() {
        val rig = newRig(cap = 4_000) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + summaries) },
                compressModelId = summaries.id,
                enableAutoCompaction = true,
                autoCompactionThresholdMode = AutoCompactionThresholdMode.TOKENS,
                autoCompactionThresholdTokensK = 1,
            )
        }
        rig.provider.script(summaries.modelId, *Array(60) { reply("Sam asked two long questions.") })
        val id = rig.newChat(
            listOf(
                UIMessage.user("question one " + "q".repeat(3_000)),
                answer("answer one " + "a".repeat(3_000), total = 300),
                UIMessage.user("question two " + "q".repeat(3_000)),
                answer("answer two " + "a".repeat(3_000), total = 5_010),
            ),
        )

        rig.send(id, "and now?")
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals("only the summary was asked for", listOf(summaries.modelId), rig.provider.requests.map { it.modelId }.distinct())
        assertEquals("token_budget", rig.persisted(id)!!.currentMessages.last().stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a reply carried on after an approval counts what it cost before`() {
        val note = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        // A read-only tool the approval policy runs unasked.
        val time = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
        )
        val rig = newRig(cap = 1_000, tools = listOf(note, time))
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "send_note", """{"to":"Dana"}""", usage = usage(800)),
            toolCall("call-2", "get_time_info", "{}", usage = usage(300)),
            reply("never asked for"),
        )
        val id = rig.newChat()
        rig.send(id, "send it, then tell me the time")
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.isPending } }
        rig.awaitIdle(id)

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("800 before and 300 after are over 1,000: no third request", 2, rig.provider.requests.size)
        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("token_budget", saved.stopReason)
        assertEquals("both calls ran", listOf(true, true), saved.getTools().map { it.isExecuted })
        assertEquals("the reply carries the whole cost", 1_100, saved.usage?.totalTokens)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
