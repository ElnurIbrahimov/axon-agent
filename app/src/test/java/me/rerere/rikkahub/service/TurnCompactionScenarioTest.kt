package me.rerere.rikkahub.service

import android.app.Application
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.fail
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A chat that is summed up before its turn starts, and a summary that fails: before the turn, and
 * before the second try of a request that was too long. A summary is a help, so its failure never
 * costs the turn. Whenever a turn sums his chat up, the summary is read once for memories. (What a
 * summary in the middle of a turn keeps: MidTurnCompactionScenarioTest.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnCompactionScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val summaries = Model(modelId = "rig-compress", displayName = "Summaries")
    private val fast = Model(modelId = "rig-fast", displayName = "Fast")
    private val backup = Model(modelId = "rig-backup", displayName = "Backup", abilities = listOf(ModelAbility.TOOL))
    private val tooLong = IllegalStateException("This model's maximum context length is 8192 tokens")

    private val summary = "Sam and Dana plan a week at the lake: the house is booked from Monday, Dana brings the boat, Sam cooks."

    private fun newRig(tools: List<Tool> = emptyList(), more: (Settings) -> Settings = { it }) = ChatEngineRig(tools) { s ->
        more(
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + summaries + fast + backup) },
                compressModelId = summaries.id,
                fastModelId = fast.id,
                memoryRelevanceCheck = false,
                enableAutoCompaction = true,
                autoCompactionThresholdMode = AutoCompactionThresholdMode.TOKENS,
                autoCompactionThresholdTokensK = 1,
            ),
        )
    }.also {
        rig = it
        it.provider.sideAnswer = ::sideWork
    }

    private fun sideWork(prompt: String): String? =
        if (DISTILL in prompt) """{"ops":[]}""" else GatedScriptedProvider.afterTheTurn(prompt)

    /** Four exchanges; the last answer reports a request far over the 1,000 token limit when [measured]. */
    private fun history(measured: Boolean = true): List<UIMessage> = (1..4).flatMap { i ->
        listOf(
            UIMessage.user("question $i " + "q".repeat(1_500)),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("answer $i " + "a".repeat(1_500))),
                usage = if (measured && i == 4) TokenUsage(promptTokens = 5_000, completionTokens = 10, totalTokens = 5_010) else null,
            ),
        )
    }

    private fun List<UIMessage>.text(): String = joinToString("\n") { it.toText() }

    private fun ChatEngineRig.askedModels(): List<String> = provider.requests.map { it.modelId }

    private fun withMemory(s: Settings): Settings = s.copy(assistants = s.assistants.map { it.copy(enableMemory = true) })

    private fun ChatEngineRig.assertReadOnceForMemories() {
        val passes = provider.sideRequests.filter { it.messages.text().contains(DISTILL) }
        assertEquals("the summary is read once for memories", 1, passes.size)
        assertTrue(passes.single().messages.text().contains(summary))
    }

    @Test
    fun `a chat over the limit is summed up before the turn, with a card and a memory pass`() {
        val rig = newRig(more = ::withMemory)
        rig.provider.script(summaries.modelId, *Array(60) { reply(summary) })
        rig.provider.script(MODEL_ID, reply("Bring a coat."))
        val id = rig.newChat(history())
        rig.provider.statusNow = { rig.service.getProcessingStatusFlow(id).value }
        // Unconfined: it runs on whatever thread writes the status line.
        val summedUpOnMain = CopyOnWriteArrayList<Boolean>()
        val compressing = rig.app.getString(R.string.chat_page_compressing)
        rig.scope.launch(Dispatchers.Unconfined) {
            rig.service.getProcessingStatusFlow(id).collect {
                if (it == compressing) summedUpOnMain += Looper.myLooper() == Looper.getMainLooper()
            }
        }

        rig.send(id, "and the weather?")
        rig.awaitIdle(id, timeoutMs = 20_000)
        rig.awaitMemoryWork(id)

        assertEquals("the whole chat is weighed off the main thread", listOf(false), summedUpOnMain)
        val first = rig.provider.requests.first()
        assertEquals("the summary comes before the turn", summaries.modelId, first.modelId)
        assertEquals("and the chat says so", compressing, first.status)
        val turn = rig.provider.requests.single { it.modelId == MODEL_ID }.messages.text()
        assertTrue("the turn starts from the summary: $turn", turn.contains(summary))
        assertFalse("without what it covers", turn.contains("question 1 "))
        assertTrue("his message goes out as he wrote it", turn.contains("and the weather?"))

        val saved = rig.persisted(id)!!.currentMessages
        val cards = saved.map { message -> message.getTools().count { it.toolName == COMPACTION_CARD } }
        assertEquals("one card, on the last answer before his message", listOf(0, 0, 0, 0, 0, 0, 0, 1, 0, 0), cards)
        assertEquals("Bring a coat.", saved.last().toText())
        rig.assertReadOnceForMemories()
        assertTrue(rig.service.errors.value.none { it.conversationId == id })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a summary that fails before the turn still sends the turn, whole`() {
        val rig = newRig()
        rig.provider.script(summaries.modelId, *Array(60) { fail("the summary model is down") })
        rig.provider.script(MODEL_ID, reply("Bring a coat."))
        val id = rig.newChat(history())

        rig.send(id, "and the weather?")
        val live = rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals("the summary was tried first", summaries.modelId, rig.askedModels().first())
        val turn = rig.provider.requests.single { it.modelId == MODEL_ID }.messages.text()
        assertTrue("the whole chat goes out", turn.contains("question 1 ") && turn.contains("answer 4 "))
        assertEquals("Bring a coat.", live.currentMessages.last().toText())
        assertTrue("no card, no notice", live.currentMessages.none { m -> m.getTools().isNotEmpty() })
        assertTrue(rig.service.errors.value.none { it.conversationId == id })
        assertEquals(null, rig.service.getProcessingStatusFlow(id).value)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a summary in the middle of a turn is read for memories too`() {
        val lookup = Tool(
            name = "get_time_info",
            description = "test tool",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("result " + "r".repeat(3_000))) },
        )
        val rig = newRig(listOf(lookup), ::withMemory)
        rig.provider.script(summaries.modelId, *Array(60) { reply(summary) })
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}", usage = TokenUsage(promptTokens = 5_000, completionTokens = 10, totalTokens = 5_010)),
            reply("It is noon."),
        )
        val id = rig.newChat(history(measured = false))

        rig.send(id, "and what time is it?")
        rig.awaitIdle(id, timeoutMs = 20_000)
        rig.awaitMemoryWork(id)

        assertEquals("the turn was under way before the summary", MODEL_ID, rig.askedModels().first())
        assertTrue("summed up after the call", summaries.modelId in rig.askedModels())
        rig.assertReadOnceForMemories()
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the summary before a second try is read for memories too`() {
        val rig = newRig(more = ::withMemory)
        rig.provider.script(MODEL_ID, GatedScriptedProvider.Step.Fail(tooLong), reply("Bring a coat."))
        rig.provider.script(summaries.modelId, *Array(60) { reply(summary) })
        val id = rig.newChat(history(measured = false))

        rig.send(id, "and the weather?")
        rig.awaitIdle(id, timeoutMs = 20_000)
        rig.awaitMemoryWork(id)

        assertEquals(listOf(MODEL_ID, summaries.modelId, MODEL_ID), rig.askedModels().fold(emptyList<String>()) { runs, m -> if (runs.lastOrNull() == m) runs else runs + m })
        rig.assertReadOnceForMemories()
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `when the summary before a second try fails, the backup model is asked`() {
        val rig = newRig { s -> s.copy(assistants = s.assistants.map { it.copy(fallbackModelIds = listOf(backup.id)) }) }
        rig.provider.script(MODEL_ID, GatedScriptedProvider.Step.Fail(tooLong))
        rig.provider.script(summaries.modelId, *Array(60) { fail("the summary model is down") })
        rig.provider.script(backup.modelId, reply("Bring a coat."))
        val id = rig.newChat(history(measured = false))
        rig.provider.statusNow = { rig.service.getProcessingStatusFlow(id).value }

        rig.send(id, "and the weather?")
        val live = rig.awaitIdle(id, timeoutMs = 20_000)

        val asked = rig.askedModels()
        assertEquals("refused, then the summary, then the backup", listOf(MODEL_ID, summaries.modelId, backup.modelId), asked.distinct())
        assertEquals("the chat's own model is not asked again", 1, asked.count { it == MODEL_ID })
        assertEquals(
            rig.app.getString(R.string.chat_page_failover_switched, "Backup", "context limit"),
            rig.provider.requests.last().status,
        )
        assertEquals("Bring a coat.", live.currentMessages.last().toText())
        assertTrue(rig.service.errors.value.none { it.conversationId == id })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `when the summary fails and there is no backup, the refusal is shown`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, GatedScriptedProvider.Step.Fail(tooLong))
        rig.provider.script(summaries.modelId, *Array(60) { fail("the summary model is down") })
        val id = rig.newChat(history(measured = false))
        rig.service.getOrCreateSession(id).acquire()

        rig.send(id, "and the weather?")
        rig.awaitIdle(id, timeoutMs = 20_000)

        val card = rig.service.errors.value.single { it.conversationId == id }
        assertEquals("the model's own refusal, not the summary's", tooLong.message, card.error.message)
        assertEquals(ChatErrorKind.CONTEXT_LIMIT, card.kind)
        assertEquals(rig.app.getString(R.string.error_title_generation), card.title)
        assertTrue(rig.service.queueState(id)!!.paused)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        /** The card's name in the saved chat, which the chat screen draws it by. */
        const val COMPACTION_CARD = "context_compaction"

        /** How the memory pass over a summary opens. */
        const val DISTILL = "This is a summary of a long conversation"
    }
}
