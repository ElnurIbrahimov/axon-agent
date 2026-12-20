package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomSpend
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.subagent.SubAgentBudget
import me.rerere.rikkahub.subagent.SubAgentEngine
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.SubAgentSpend
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import kotlin.uuid.Uuid

/**
 * B7a, CT-3: a helper a crew chat (room) starts counts in that chat's daily spend, so a room past
 * its limit starts no more of them. A helper's turns run in its own child chat, and nothing used
 * to add them to the room's spend. Also what the run itself records: its tokens on the run and in
 * its ledger row, which the daily helper budget sums (was a text pin on SubAgentEngine.kt).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewHelperSpendScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val rex = Assistant(name = "Rex")
    private val usage = TokenUsage(promptTokens = 100, completionTokens = 50, totalTokens = 150)

    private fun spares(n: Int = 12) = Array(n) { reply("[]") }

    /** A chat that is saved (an empty new chat has no row yet). */
    private fun savedChat(rig: ChatEngineRig): Uuid = rig.newChat(
        listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Plan the trip"))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("On it."))),
        ),
    )

    private fun dispatch(rig: ChatEngineRig, host: Uuid, chat: Uuid, task: String, timeoutSeconds: Int? = null): SubAgentEngine.DispatchResult =
        rig.drive(timeoutMs = 30_000) {
            rig.koin.get<SubAgentEngine>().dispatch(
                parentAssistantId = host.toString(),
                parentChatId = chat.toString(),
                request = timeoutSeconds?.let { SubAgentRequest(task = task, timeoutSeconds = it) } ?: SubAgentRequest(task = task),
            )
        }

    /** A saved work room of the current assistant and Rex, with [config] applied to its settings. */
    private fun room(rig: ChatEngineRig, config: (RoomConfig) -> RoomConfig = { it }): Uuid {
        val id = savedChat(rig)
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(rex.id),
                    roomConfig = config(c.roomConfig.copy(kind = RoomKind.WORK)),
                )
            }
            rig.service.persistLiveState(id)
        }
        checkNotNull(rig.service.rooms)
        return id
    }

    @Test
    fun `a room's helper is booked into its spend, and the room past its limit starts no more`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("The number is 555-0100.", usage = usage), *spares())
        val id = savedChat(rig)
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(rex.id),
                    // A limit so small that one helper's 150 tokens on a model with no price use it up.
                    roomConfig = c.roomConfig.copy(kind = RoomKind.WORK).withCap(0.0001),
                )
            }
            rig.service.persistLiveState(id)
        }
        // The room side is what books helpers; it is up whenever a room has run a round.
        checkNotNull(rig.service.rooms)
        val host = rig.service.getConversationFlow(id).value.assistantId

        val first = dispatch(rig, host, id, "Find the hotel's phone number")

        val run = (first as SubAgentEngine.DispatchResult.Ok).run
        assertEquals(SubAgentStatus.SUCCEEDED, run.status)
        assertEquals("the run carries its tokens", 100L to 50L, run.tokensIn to run.tokensOut)
        assertEquals(
            "its ledger row carries them, so the daily helper budget counts them",
            150L,
            rig.drive { SubAgentBudget.usedToday(rig.koin.get<AgentRunRepository>()) }!!.tokens,
        )
        // Read from the database: the room's session may have gone idle while the helper ran.
        val saved = rig.persisted(id)!!.roomConfig.spentToday(LocalDate.now().toString())
        assertEquals("the room's spend has the helper's tokens", 150L, saved.tokens)
        assertEquals("on a model with no price they count as unpriced", 150L, saved.unpricedTokens)

        val second = dispatch(rig, host, id, "And its address")

        val refused = second as SubAgentEngine.DispatchResult.Reject
        assertEquals(SubAgentSpend.CREW_BUDGET_ERROR, refused.error)
        assertTrue(refused.detail, refused.detail.contains("budget"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a helper that runs out of time still counts its tokens, on the run, in the ledger and in the room`() {
        // The reply has reported its usage, then hangs past the run's one-second limit.
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        val hanging = GatedScriptedProvider.Step.Reply(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Still looking…")), usage = usage),
            pauseAfterChunk = USAGE_CHUNK,
        )
        rig.provider.script(MODEL_ID, hanging, *spares())
        val id = room(rig)
        val host = rig.service.getConversationFlow(id).value.assistantId

        val run = (dispatch(rig, host, id, "Find the hotel's phone number", timeoutSeconds = 1) as SubAgentEngine.DispatchResult.Ok).run

        assertEquals(SubAgentStatus.TIMED_OUT, run.status)
        assertEquals("the run carries its tokens", 100L to 50L, run.tokensIn to run.tokensOut)
        assertEquals(150L, rig.drive { SubAgentBudget.usedToday(rig.koin.get<AgentRunRepository>()) }!!.tokens)
        assertEquals(150L, rig.persisted(id)!!.roomConfig.spentToday(LocalDate.now().toString()).tokens)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `carry on anyway lets the running task's own helpers start, and only while it runs`() {
        val leadModel = Model(modelId = LEAD, displayName = "Lead model", abilities = listOf(ModelAbility.TOOL))
        val helperModel = Model(modelId = HELPER, displayName = "Helper model")
        val outcomes = java.util.concurrent.CopyOnWriteArrayList<SubAgentEngine.DispatchResult>()
        var target: Pair<Uuid, Uuid>? = null
        // What a member's subagent_dispatch does, from inside the task's own turn.
        val probe = Tool(name = "probe_dispatch", description = "test tool", execute = {
            val (lead, chat) = checkNotNull(target)
            val outcome = org.koin.java.KoinJavaComponent.getKoin().get<SubAgentEngine>()
                .dispatch(lead.toString(), chat.toString(), SubAgentRequest(task = "Find the hotel's phone number"))
            outcomes += outcome
            listOf(UIMessagePart.Text(if (outcome is SubAgentEngine.DispatchResult.Ok) "started" else "refused"))
        })
        val rig = ChatEngineRig(listOf(probe)) { s ->
            val provider = s.providers.single() as ProviderSetting.OpenAI
            s.copy(
                providers = listOf(provider.copy(models = provider.models + leadModel + helperModel)),
                assistants = s.assistants.map {
                    if (it.id == s.assistantId) it.copy(chatModelId = leadModel.id, subAgentModelId = helperModel.id) else it
                } + rex,
            )
        }.also { rig = it }
        rig.provider.script(LEAD, toolCall("p1", "probe_dispatch", "{}"), reply("No plan needed: the helper has it."), *spares())
        rig.provider.script(HELPER, reply("The number is 555-0100."), *spares())
        rig.provider.script(MODEL_ID, *spares())
        val today = LocalDate.now().toString()
        val id = room(rig) { config ->
            // Today's limit is used up, and the task stopped to ask about it.
            config.withCap(0.0001).copy(spend = RoomSpend(day = today, tokens = 1_000, unpricedTokens = 1_000))
        }
        val host = rig.service.getConversationFlow(id).value.assistantId
        target = host to id
        // The probe is a test tool no policy row knows, so it would ask; he allowed it in this chat.
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.grantForChat(id, "probe_dispatch")
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomConfig = c.roomConfig.copy(
                        teamTask = TeamTaskState(
                            id = "t1",
                            goal = "Find the hotel's phone number",
                            lead = host.toString(),
                            phase = TeamPhase.ASK_OWNER,
                            resumeTo = TeamPhase.PLANNING,
                            question = BUDGET_QUESTION,
                            startedAtMs = System.currentTimeMillis(),
                        ),
                    ),
                )
            }
            rig.service.persistLiveState(id)
        }

        rig.send(id, "Carry on")
        rig.awaitState(id, timeoutMs = 30_000) { it.roomConfig.teamTask?.question == RoomTaskFlow.NO_PLAN }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue("${outcomes.toList()}", outcomes.single() is SubAgentEngine.DispatchResult.Ok)
        val after = dispatch(rig, host, id, "And its address")
        assertEquals(
            "the waiver ended with the task's run",
            SubAgentSpend.CREW_BUDGET_ERROR,
            (after as SubAgentEngine.DispatchResult.Reject).error,
        )
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.clearChat(id)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a helper from a one-to-one chat books nothing and is never refused`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Done.", usage = usage), reply("Done again.", usage = usage), *spares())
        val id = savedChat(rig)
        rig.drive {
            rig.service.updateConversationState(id) { c -> c.copy(roomConfig = c.roomConfig.withCap(0.0001)) }
            rig.service.persistLiveState(id)
        }
        checkNotNull(rig.service.rooms)
        val host = rig.service.getConversationFlow(id).value.assistantId

        assertTrue(dispatch(rig, host, id, "one") is SubAgentEngine.DispatchResult.Ok)
        assertTrue(dispatch(rig, host, id, "two") is SubAgentEngine.DispatchResult.Ok)
        assertEquals(0L, rig.persisted(id)!!.roomConfig.spentToday(LocalDate.now().toString()).tokens)
    }

    private companion object {
        const val LEAD = "lead-model"
        const val HELPER = "helper-model"

        /** The streamed reply's chunks: text start, two deltas, text end, then the usage (4) and the finish. */
        const val USAGE_CHUNK = 4

        /** What the task asks when today's limit stops it (ChatRoomTeamTask.BUDGET). */
        const val BUDGET_QUESTION = "Today's room budget is used up. Carry on anyway?"
    }

    @Test
    fun `the daily-limit check before a dispatch reads the crew chat's row, not its messages`() {
        val rig = ChatEngineRig(recordQueries = true) { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        val id = room(rig)
        // Not open: the check reads it from the database, on every dispatch.
        rig.drive { rig.service.dropSession(id) }
        rig.queries.clear()

        rig.drive { rig.service.rooms.crewBudgetRefusal(id) }

        val nodeReads = rig.queries.filter { "FROM message_node WHERE conversation_id = ?" in it }
        assertEquals("message reads for a check that reads none: $nodeReads", 0, nodeReads.size)
    }

    @Test
    fun `booking a helper's spend into a crew chat does not rebuild its search index`() {
        val rig = ChatEngineRig(recordQueries = true) { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        val id = room(rig)
        rig.queries.clear()

        rig.drive {
            rig.service.rooms.bookHelperRun(
                id,
                listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Found it.")), usage = usage)),
            )
        }

        val indexWork = rig.queries.filter { "message_fts" in it }
        assertEquals("search-index statements for a spend change: $indexWork", 0, indexWork.size)
        assertEquals("the spend is saved", 150L, rig.persisted(id)!!.roomConfig.spentToday(LocalDate.now().toString()).tokens)
    }
}
