package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.room.TeamItem
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid

/**
 * B7b, CT-4 and CT-5: hybrid crew tasks in a crew chat (design §5). Read items of the lead's seats
 * run as helpers, each in its own chat, their rows claimed for the run before it starts and settled
 * from it; an act item is an attended turn that parks on its approval; and everything that may not
 * run as a helper (an unknown kind, a helper the engine refuses, a task stored before helpers)
 * runs attended in the same step, never skipped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewHybridTaskScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val leadModel = Model(modelId = LEAD, displayName = "Lead model", abilities = listOf(ModelAbility.TOOL))
    private val rexModel = Model(modelId = REX, displayName = "Rex model", abilities = listOf(ModelAbility.TOOL))
    private val junoModel = Model(modelId = JUNO, displayName = "Juno model", abilities = listOf(ModelAbility.TOOL))
    private val rex = Assistant(name = "Rex", roomRole = "looks things up", chatModelId = rexModel.id, tags = listOf(CREW_MEMBERS_TAG_ID), enableMemory = false)
    private val juno = Assistant(name = "Juno", roomRole = "prices", chatModelId = junoModel.id, tags = listOf(CREW_MEMBERS_TAG_ID), enableMemory = false)
    private val rexSeat = SubAgentProfile(name = "Rex", description = "looks things up", linkedAssistantId = rex.id)
    private val junoSeat = SubAgentProfile(name = "Juno", description = "prices", linkedAssistantId = juno.id)

    /** A read a helper proves its work with (READ_ONLY: a helper may run it). */
    private val clock = Tool(name = "get_time_info", description = "test tool", execute = { listOf(UIMessagePart.Text("""{"time":"10:00"}""")) })

    /** An act that asks every time. */
    private val sent = CopyOnWriteArrayList<String>()
    private val note = Tool(name = "send_note", description = "test tool", needsApproval = { true }, execute = { input ->
        sent += input.toString()
        listOf(UIMessagePart.Text("sent"))
    })

    private fun crewRig(seats: List<SubAgentProfile> = listOf(rexSeat, junoSeat), extra: List<Assistant> = emptyList()): ChatEngineRig {
        val made = ChatEngineRig(listOf(clock, note)) { s ->
            val provider = s.providers.single() as ProviderSetting.OpenAI
            s.copy(
                providers = listOf(provider.copy(models = provider.models + leadModel + rexModel + junoModel)),
                assistants = s.assistants.map {
                    if (it.id == s.assistantId) it.copy(name = "Marianne", chatModelId = leadModel.id, subAgents = seats) else it
                } + rex + juno + extra,
            )
        }.also { rig = it }
        var n = 0
        made.koin.loadModules(
            listOf(module { single { RoomTaskStore(get(), newId = { n++; "${n}a1b2c3d-0000-4000-8000-000000000000" }) } }),
            allowOverride = true,
        )
        return made
    }

    private fun spares(n: Int = 12) = Array(n) { reply("[]") }

    /** A work crew chat: the lead hosts, Rex and Juno (its crew members) are in it. */
    private fun crewChat(rig: ChatEngineRig): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(rex.id, juno.id),
                    roomConfig = c.roomConfig.copy(kind = RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun rows(rig: ChatEngineRig, id: Uuid) =
        rig.drive { rig.koin.get<RoomTaskStore>().read(id.toString()) }.associateBy { RoomTaskFlow.shortId(it.id) }

    private fun streamed(rig: ChatEngineRig, model: String) = rig.provider.requests.filter { it.streamed && it.modelId == model }

    private fun helperRequests(rig: ChatEngineRig) =
        rig.provider.requests.filter { r -> r.streamed && r.messages.any { it.toText().contains("Call nothing to complete it") } }

    private fun crewRuns(rig: ChatEngineRig) =
        rig.koin.get<SubAgentRegistry>().list(activeOnly = false).filter { it.teamId?.startsWith("crewtask:") == true }

    @Test
    fun `CT-4 two reads run as helpers with their rows claimed and settled, the act parks on approval, then the task finishes`() {
        val rig = crewRig()
        rig.provider.script(
            LEAD,
            toolCall(
                "plan-1", "room_task",
                """{"action":"plan","items":[""" +
                    """{"title":"Find the museum's hours","assignee":"Rex","done_when":"hours named","kind":"read"},""" +
                    """{"title":"Find the ticket price","assignee":"Juno","done_when":"a price","kind":"read"},""" +
                    """{"title":"Send the note","assignee":"Rex","done_when":"sent","kind":"act"}]}""",
            ),
            reply("Rex and Juno look it up; Rex sends the note."),
            reply("Next: the note."),
            reply("DONE"),
            reply("Open 9 to 5 [#1a1b2c], tickets 12 euros [#2a1b2c], note sent [#3a1b2c]."),
            *spares(),
        )
        rig.provider.script(
            REX,
            // His helper run first, then his attended turn on the act item.
            toolCall("t-1", "get_time_info", "{}"),
            reply("Open 9 to 5."),
            toolCall("note-1", "send_note", """{"text":"9 to 5, 12 euros"}"""),
            toolCall("done-3", "room_task", """{"action":"complete","task_id":"3a1b2c","result":"Sent"}"""),
            reply("Sent."),
            *spares(),
        )
        rig.provider.script(
            JUNO,
            toolCall("t-2", "get_time_info", "{}"),
            reply("Tickets cost 12 euros."),
            reply("ALL OK"),
            *spares(),
        )
        rig.provider.script(MODEL_ID, *spares())
        val id = crewChat(rig)

        rig.send(id, "Crew task: find the hours and the price, then send the note")
        val parked = rig.awaitState(id, timeoutMs = 60_000) { c ->
            c.roomConfig.teamTask?.question?.contains("waiting for your OK") == true
        }
        rig.awaitIdle(id, timeoutMs = 10_000)

        // The two reads: helper runs, each in its own chat, their rows claimed for the run and settled from it.
        val runs = crewRuns(rig)
        assertEquals(2, runs.size)
        assertTrue(runs.all { it.status == SubAgentStatus.SUCCEEDED && !it.runInBackground })
        assertEquals(2, runs.mapNotNull { it.childConversationId }.toSet().size)
        val board = rows(rig, id)
        val task = parked.roomConfig.teamTask!!
        for ((ref, result) in listOf("1a1b2c" to "Open 9 to 5.", "2a1b2c" to "Tickets cost 12 euros.")) {
            val row = board.getValue(ref)
            assertEquals(ref, RoomTaskEntity.Status.DONE.wire, row.status)
            assertEquals(result, row.result)
            assertTrue("$ref names its run", row.runId != null && row.runId in runs.map { it.id })
            assertEquals(row.runId, task.items.getValue(row.id).runId)
            assertEquals(listOf("get_time_info"), task.items.getValue(row.id).proofTools)
        }
        assertFalse("helpers post nothing into the chat", parked.currentMessages.any { it.toText() == "Open 9 to 5." || it.toText() == "Tickets cost 12 euros." })
        // C1: their words reached the act's turn through the board: the chat's checks see them.
        assertEquals("subagent_dispatch", me.rerere.rikkahub.data.ai.tools.ShellRisk.untrustedSourceInChat(parked.currentMessages))
        val record = parked.currentMessages.single { it.appOrigin == me.rerere.rikkahub.data.ai.tools.CrewNotes.CREW_RESULTS_ORIGIN }
        assertEquals(2, record.parts.filterIsInstance<UIMessagePart.SubAgentResult>().size)
        // The act: Rex's own turn in the chat, waiting on its card.
        val card = parked.currentMessages.flatMap { it.getTools() }.single { it.toolCallId == "note-1" }
        assertTrue(card.approvalState is ToolApprovalState.Pending)
        assertTrue("nothing sent before the OK", sent.isEmpty())
        assertEquals("helpers count as turns: two reads, a check, the act", 4, task.turnsUsed)

        rig.drive { rig.service.handleToolApproval(id, "note-1", approved = true) }
        rig.awaitState(id, timeoutMs = 20_000) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.toolCallId == "done-3" && it.isExecuted } }
        rig.awaitIdle(id, timeoutMs = 10_000)
        rig.send(id, "Carry on")
        val done = rig.awaitState(id, timeoutMs = 30_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("sent once, after the OK", 1, sent.size)
        assertEquals(RoomTaskEntity.Status.DONE.wire, rows(rig, id).getValue("3a1b2c").status)
        val answer = done.currentMessages.single { it.toText().startsWith("Open 9 to 5 [") }
        val report = answer.annotations.filterIsInstance<UIMessageAnnotation.TeamReport>().single()
        assertEquals(listOf("verified", "verified", "verified"), report.proofs.map { it.verdict })
        assertEquals(listOf("get_time_info"), report.proofs.first().tools)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-5 an item with an unknown kind is an attended turn, never a helper`() {
        val rig = crewRig()
        rig.provider.script(
            LEAD,
            toolCall("plan-1", "room_task", """{"action":"plan","items":[{"title":"Look up the hours","assignee":"Rex","kind":"lookup"}]}"""),
            reply("Rex has it."),
            reply("DONE"),
            reply("Open 9 to 5 [#1a1b2c]."),
            *spares(),
        )
        rig.provider.script(
            REX,
            toolCall("done-1", "room_task", """{"action":"complete","task_id":"1a1b2c","result":"9 to 5"}"""),
            reply("Done."),
            *spares(),
        )
        rig.provider.script(JUNO, reply("ALL OK"), *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = crewChat(rig)

        rig.send(id, "Crew task: find the hours")
        val done = rig.awaitState(id, timeoutMs = 60_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(TeamItem.KIND_ACT, done.roomConfig.teamTask!!.items.values.single().kind)
        assertTrue("no helper ran", crewRuns(rig).isEmpty() && helperRequests(rig).isEmpty())
        assertNull(rows(rig, id).getValue("1a1b2c").runId)
        assertTrue("Rex took it in the chat", streamed(rig, REX).first().messages.any { it.toText().contains("## Team task: your item #1a1b2c") })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-5 a helper the engine refuses releases its claim and runs attended in the same step`() {
        // Two seats share Rex's name, so the engine refuses the team (a loud error, never a guess).
        val twin = Assistant(name = "rex", chatModelId = rexModel.id, tags = listOf(CREW_MEMBERS_TAG_ID), enableMemory = false)
        val rig = crewRig(seats = listOf(rexSeat, junoSeat, SubAgentProfile(name = "rex", linkedAssistantId = twin.id)), extra = listOf(twin))
        rig.provider.script(
            LEAD,
            toolCall("plan-1", "room_task", """{"action":"plan","items":[{"title":"Find the hours","assignee":"Rex","kind":"read"}]}"""),
            reply("Rex has it."),
            reply("DONE"),
            reply("Open 9 to 5 [#1a1b2c]."),
            *spares(),
        )
        rig.provider.script(
            REX,
            toolCall("done-1", "room_task", """{"action":"complete","task_id":"1a1b2c","result":"9 to 5"}"""),
            reply("Done."),
            *spares(),
        )
        rig.provider.script(JUNO, reply("ALL OK"), *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = crewChat(rig)

        rig.send(id, "Crew task: find the hours")
        val done = rig.awaitState(id, timeoutMs = 60_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val task = done.roomConfig.teamTask!!
        assertTrue("no helper started", crewRuns(rig).isEmpty() && helperRequests(rig).isEmpty())
        val row = rows(rig, id).getValue("1a1b2c")
        assertEquals(RoomTaskEntity.Status.DONE.wire, row.status)
        assertNull("the refused run's claim went", row.runId)
        assertNull(task.items.getValue(row.id).runId)
        assertTrue("Rex took it in the chat", streamed(rig, REX).first().messages.any { it.toText().contains("## Team task: your item #1a1b2c") })
        assertEquals("Rex's turn and the one check: the refusal cost no extra step", 2, task.turnsUsed)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-5 a task stored before helpers stays fully attended`() {
        val rig = crewRig()
        rig.provider.script(LEAD, reply("DONE"), reply("Open 9 to 5 [#1a1b2c]."), *spares())
        rig.provider.script(
            REX,
            toolCall("done-1", "room_task", """{"action":"complete","task_id":"1a1b2c","result":"9 to 5"}"""),
            reply("Done."),
            *spares(),
        )
        rig.provider.script(JUNO, reply("ALL OK"), *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = crewChat(rig)
        val host = rig.service.getConversationFlow(id).value.assistantId
        rig.drive {
            val store = rig.koin.get<RoomTaskStore>()
            val item = store.add(id.toString(), "Find the hours", roundId = "t1")!!
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomConfig = c.roomConfig.copy(
                        teamTask = TeamTaskState(
                            id = "t1",
                            goal = "Find the hours",
                            lead = host.toString(),
                            phase = TeamPhase.ASK_OWNER,
                            resumeTo = TeamPhase.RUNNING,
                            question = RoomTaskFlow.STUCK,
                            // A run id left from an earlier helper: the attended turn now owns the item.
                            items = mapOf(item to TeamItem(assignee = rex.id.toString(), kind = TeamItem.KIND_READ, runId = "stale-run")),
                            startedAtMs = System.currentTimeMillis(),
                            // As stored before B7: no "helpers" key, so false.
                        ),
                    ),
                )
            }
            rig.service.persistLiveState(id)
        }

        rig.send(id, "Carry on")
        val done = rig.awaitState(id, timeoutMs = 60_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertFalse(done.roomConfig.teamTask!!.helpers)
        assertEquals("the turn's item is no run's any more", null, done.roomConfig.teamTask!!.items.values.single().runId)
        assertTrue("no helper ran for an old task", crewRuns(rig).isEmpty() && helperRequests(rig).isEmpty())
        assertTrue("Rex took his read in the chat", streamed(rig, REX).first().messages.any { it.toText().contains("## Team task: your item #1a1b2c") })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        const val LEAD = "lead-model"
        const val REX = "rex-model"
        const val JUNO = "juno-model"
    }
}
