package me.rerere.rikkahub.service

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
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
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderRetriesExhaustedException
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.DeviceLock
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.testsupport.chat.AppForeground
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.fail
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * How a turn ends when it does not simply finish: its chat was deleted under it, a reflection that
 * sees no way on, a continuation that fails in its turn, every backup model down, no time left. And
 * what every end does: the phone is free for the next agent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnEndingScenarioTest {

    private var rig: ChatEngineRig? = null
    private val stepsBefore = ToolRuntimeLimits.maxToolSteps
    private val budgetBefore = ToolRuntimeLimits.turnBudgetMs
    private val granted = mutableListOf<Uuid>()
    private val foreground = AppForeground()

    @Before
    fun setUp() {
        // In front, "no notice" would hold for any turn.
        foreground.set(inFront = false)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        ToolRuntimeLimits.turnBudgetMs = budgetBefore
        granted.forEach(ToolApprovalAllowList::clearChat)
        DeviceLock.holder.value?.let { DeviceLock.release(it.key) }
        rig?.close()
        foreground.restore()
    }

    /** The chat's agent drives the phone, as after a tap: other agents wait until it is given back. */
    private fun takePhone(id: Uuid) {
        assertNull("free before", DeviceLock.tryTake(DeviceLock.Holder(DeviceLock.keyOf(id, null), "This chat"), System.currentTimeMillis()))
    }

    // ---- the phone ----

    @Test
    fun `a finished turn gives the phone back`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Done."))
        val id = rig.newChat()
        takePhone(id)

        rig.send(id, "open the clock")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertNull("the next agent need not wait", DeviceLock.holder.value)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private val fast = Model(modelId = "rig-fast", displayName = "Fast")
    private val second = Model(modelId = "rig-second", displayName = "Second", abilities = listOf(ModelAbility.TOOL))
    private val third = Model(modelId = "rig-third", displayName = "Third", abilities = listOf(ModelAbility.TOOL))

    private fun usage(prompt: Int, out: Int) = TokenUsage(promptTokens = prompt, completionTokens = out, totalTokens = prompt + out)

    /** A read-only tool the approval policy runs unasked. */
    private val time = Tool(
        name = "get_time_info",
        description = "time",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
    )

    private fun ChatEngineRig.cards(id: Uuid): List<ChatError> = service.errors.value.filter { it.conversationId == id }

    private fun ChatEngineRig.reflectionOn(id: Uuid): UIMessageAnnotation.Reflection =
        persisted(id)!!.currentMessages.last().annotations.filterIsInstance<UIMessageAnnotation.Reflection>().single()

    // ---- deleted under it ----

    @Test
    fun `a chat deleted while its reply is written leaves nothing behind`() {
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + fast) },
                fastModelId = fast.id,
                displaySetting = s.displaySetting.copy(enableNotificationOnMessageGeneration = true, enableLiveUpdateNotification = true),
            )
        }.also { rig = it }
        rig.provider.sideAnswer = GatedScriptedProvider.Companion::afterTheTurn
        rig.provider.script(MODEL_ID, reply("Let me check the trains", pauseAfterChunk = 1))
        val id = rig.newChat(listOf(UIMessage.user("Where do we meet?"), UIMessage.assistant("At the lake.")))
        val ended = CopyOnWriteArrayList<TurnDone>()
        rig.scope.launch { rig.service.turnDoneFlow.collect { ended += it } }
        // A long task runs in it, with "Allow for this task" given to the shell.
        rig.service.startLongTask(id, minutes = 30, capUsd = null)
        rig.awaitValue { rig.service.longTasks.value[id] }
        granted += id

        rig.send(id, "Any news?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        ToolApprovalAllowList.grantForChat(id, "termux_run_command")
        takePhone(id)
        rig.drive { rig.service.deleteConversation(rig.service.getConversationFlow(id).value) }
        rig.drive(timeoutMs = 10_000) {
            while (rig.provider.cancelled.isEmpty() || id in rig.service.generatingConversationIds()) delay(10)
            // The turn's end runs after its job is cancelled.
            delay(500)
        }

        assertNull("nothing was written", rig.persisted(id))
        assertFalse("no session stands in for the gone chat", rig.service.sessions.containsKey(id))
        assertEquals("it ends as a stopped turn: nobody is told it is done", 0, ended.size)
        assertEquals("no title, no extraction", 0, rig.provider.sideRequests.size)
        assertEquals("no error card", 0, rig.cards(id).size)
        assertEquals("no notice", 0, rig.app.getSystemService(NotificationManager::class.java).activeNotifications.size)
        assertFalse("its long task ended", id in rig.service.longTasks.value)
        assertFalse("and the task's shell grant with it", ToolApprovalAllowList.hasLiveShellGrant(id))
        assertNull("the phone is free", DeviceLock.holder.value)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- a reflection that gives up ----

    @Test
    fun `a reflection that gives up leaves the stop, says why, and the turn still gets its closing words`() {
        ToolRuntimeLimits.maxToolSteps = 1
        val rig = ChatEngineRig(listOf(time)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            // The reflection (no fast model set, so the chat model).
            reply("GIVE_UP: The office does not publish its hours."),
            reply("I read the time; the hours are not public."),
        )
        val id = rig.newChat()

        rig.send(id, "is it open?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the step, the reflection, the closing words", listOf(true, false, true), rig.provider.requests.map { it.streamed })
        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("max_steps", saved.stopReason)
        assertTrue(saved.toText(), saved.toText().endsWith("I read the time; the hours are not public."))
        val why = rig.reflectionOn(id)
        assertTrue(why.gaveUp)
        assertEquals("The office does not publish its hours.", why.note)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stopped turn that has its closing words already is reflected on once it is over`() {
        ToolRuntimeLimits.maxToolSteps = 1
        val rig = ChatEngineRig(listOf(time)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            GatedScriptedProvider.Step.Reply(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(toolCallId = "call-1", toolName = "get_time_info", input = "{}"),
                        UIMessagePart.Text("The time is all I can read."),
                    ),
                ),
            ),
            reply("GIVE_UP: Nothing else to read here."),
        )
        val id = rig.newChat()

        rig.send(id, "is it open?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the step, the reflection, and no second closing", listOf(true, false), rig.provider.requests.map { it.streamed })
        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("max_steps", saved.stopReason)
        assertEquals("The time is all I can read.", (saved.parts.last() as? UIMessagePart.Text)?.text)
        val why = rig.reflectionOn(id)
        assertTrue(why.gaveUp)
        assertEquals("Nothing else to read here.", why.note)
        assertNull("the status line is clear", rig.service.getProcessingStatusFlow(id).value)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- a continuation that fails too ----

    /** A reply whose stream breaks with an overload after it was billed: picked up once, on its own. */
    private fun billedThenBroken() = GatedScriptedProvider.Step.Reply(
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("The ferry leaves")), usage = usage(100, 10)),
        // Start, two deltas, end, usage.
        failAfterChunk = 4,
        failure = HttpException("overloaded", statusCode = 503),
    )

    @Test
    fun `a continuation that fails too leaves the reply with what it cost before`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, billedThenBroken(), fail("the provider refused the request"))
        val id = rig.newChat()
        rig.service.getOrCreateSession(id).acquire()

        rig.send(id, "When does the ferry leave?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("one request, one continuation", 2, rig.provider.requests.size)
        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("The ferry leaves", saved.toText())
        assertEquals("the first request's cost is back", 110, saved.usage?.totalTokens)
        assertEquals("failed", saved.stopReason)
        assertEquals("one card, for the second failure", "the provider refused the request", rig.cards(id).single().error.message)
        assertTrue("what he queues next waits", rig.service.queueState(id)!!.paused)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a continuation he stops leaves the reply with what it cost before`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, billedThenBroken(), reply(" at nine sharp", pauseAfterChunk = 1))
        val id = rig.newChat()

        rig.send(id, "When does the ferry leave?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2), timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.last().toText() == "The ferry leaves at nin" }
        rig.drive { rig.service.stopGeneration(id) }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("The ferry leaves at nin", saved.toText())
        assertEquals("the first request's cost is back", 110, saved.usage?.totalTokens)
        assertEquals("cancelled", saved.stopReason)
        assertEquals("no card: he stopped it", 0, rig.cards(id).size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- no time left ----

    @Test
    fun `a backup gets what is left of the turn's time, not a new budget`() {
        ToolRuntimeLimits.turnBudgetMs = 60_000
        val rig = ChatEngineRig(listOf(time)) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + second) },
                assistants = s.assistants.map { it.copy(fallbackModelIds = listOf(second.id)) },
            )
        }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            GatedScriptedProvider.Step.Fail(ProviderRetriesExhaustedException("the first gave up", HttpException("unavailable", statusCode = 503))),
        )
        rig.provider.script(second.modelId, reply("It is noon."))
        // The second request takes longer than the whole turn may, and then fails.
        rig.provider.statusNow = {
            if (rig.provider.requests.size == 1) ShadowSystemClock.advanceBy(Duration.ofSeconds(90))
            null
        }
        val id = rig.newChat()

        rig.send(id, "what time is it?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the backup was not asked: the time was up", listOf(MODEL_ID, MODEL_ID), rig.provider.requests.map { it.modelId })
        assertEquals("turn_budget", rig.persisted(id)!!.currentMessages.last().stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- every backup down ----

    @Test
    fun `when every backup model fails too the card names them all`() {
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + second + third) },
                assistants = s.assistants.map { it.copy(fallbackModelIds = listOf(second.id, third.id)) },
            )
        }.also { rig = it }
        fun down(message: String) = GatedScriptedProvider.Step.Fail(ProviderRetriesExhaustedException(message, HttpException("unavailable", statusCode = 503)))
        rig.provider.script(MODEL_ID, down("the first gave up"))
        rig.provider.script(second.modelId, down("the second gave up"))
        rig.provider.script(third.modelId, down("the third gave up"))
        val id = rig.newChat()
        rig.service.getOrCreateSession(id).acquire()
        rig.provider.statusNow = { rig.service.getProcessingStatusFlow(id).value }

        rig.send(id, "hi")
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(MODEL_ID, second.modelId, third.modelId), rig.provider.requests.map { it.modelId })
        assertEquals(
            "the status line says each switch",
            listOf(
                null,
                rig.app.getString(R.string.chat_page_failover_switched, "Second", "server error 503"),
                rig.app.getString(R.string.chat_page_failover_switched, "Third", "server error 503"),
            ),
            rig.provider.requests.map { it.status },
        )
        val card = rig.cards(id).single()
        assertEquals(rig.app.getString(R.string.error_title_generation_failover, "Rig model -> Second -> Third"), card.title)
        assertEquals("the last one's failure", "the third gave up", card.error.message)
        assertEquals("with Retry and Switch model", ChatErrorOrigin.REPLY, card.origin)
        assertTrue(rig.service.queueState(id)!!.paused)
        assertEquals("no reply was left behind", listOf(MessageRole.USER), live.currentMessages.map { it.role })
        assertNull("the status line is clear", rig.service.getProcessingStatusFlow(id).value)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
