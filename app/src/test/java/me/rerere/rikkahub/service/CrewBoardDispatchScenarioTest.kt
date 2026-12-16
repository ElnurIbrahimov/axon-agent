package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.subagent.SubAgentEngine
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.subagent.subagentDispatchTool
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B7b: subagent_dispatch with task_id, what room_delegate did (design §6.1). In a crew chat with a
 * board the item is claimed for the helper's run before it starts (with a lease that outlasts the
 * run), the helper works in the background, and its result settles the row when the room next
 * reconciles its workers. Anywhere else, or for work it may not take, it is refused and claims
 * nothing; a run that cannot start gives the claim back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewBoardDispatchScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val rex = Assistant(name = "Rex")

    private fun spares(n: Int = 16) = Array(n) { reply("[]") }

    /** A saved chat (a new empty one has no row, and a late result goes only to a saved chat). */
    private fun chat(rig: ChatEngineRig, mode: RoomMode, kind: RoomKind?): Uuid {
        val id = rig.newChat(
            listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Plan the museum visit"))),
                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("On it."))),
            ),
        )
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = mode, roomHostId = c.assistantId, participants = listOf(rex.id), roomConfig = c.roomConfig.copy(kind = kind))
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun host(rig: ChatEngineRig, id: Uuid) = rig.service.getConversationFlow(id).value.assistantId.toString()

    private fun addRow(rig: ChatEngineRig, id: Uuid, title: String): String = rig.drive { rig.koin.get<RoomTaskStore>().add(id.toString(), title)!! }

    private fun handOff(rig: ChatEngineRig, id: Uuid, taskId: String, agent: String? = null): SubAgentEngine.BoardResult = rig.drive(timeoutMs = 30_000) {
        rig.koin.get<SubAgentEngine>().dispatchForBoardItem(
            parentAssistantId = host(rig, id),
            parentChatId = id.toString(),
            taskId = taskId,
            request = SubAgentRequest(task = "Find the museum's hours", agentName = agent),
        )
    }

    @Test
    fun `an item handed to a helper is claimed for its run, and the run's result settles it`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Open 9 to 5."), *spares())
        val id = chat(rig, RoomMode.OPEN_FLOOR, RoomKind.WORK)
        val row = addRow(rig, id, "Find the museum's hours")
        // The item is on the room's crew task: its run is recorded there (B7 fix round).
        val host = rig.service.getConversationFlow(id).value.assistantId
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomConfig = c.roomConfig.copy(
                        teamTask = me.rerere.rikkahub.room.RoomTaskFlow.start("find the hours", host, "t1", 0)
                            .copy(phase = me.rerere.rikkahub.room.TeamPhase.RUNNING, items = mapOf(row to me.rerere.rikkahub.room.TeamItem(assignee = host.toString()))),
                    ),
                )
            }
        }
        val before = System.currentTimeMillis()

        val ok = handOff(rig, id, RoomTaskFlow.shortId(row)) as SubAgentEngine.BoardResult.Ok
        assertEquals("the task's item knows its run", ok.run.id, rig.service.getConversationFlow(id).value.roomConfig.teamTask!!.items.getValue(row).runId)

        assertEquals(row, ok.taskId)
        assertTrue("the helper works in the background", ok.run.runInBackground)
        val claimed = rig.drive { rig.koin.get<RoomTaskStore>().find(row) }!!
        assertEquals(RoomTaskEntity.Status.CLAIMED.wire, claimed.status)
        assertEquals("the claim names the run", ok.run.id, claimed.runId)
        assertEquals(host(rig, id), claimed.ownerMember)
        assertTrue("the lease outlasts the longest run", claimed.leaseUntilMs!! - before > 30 * 60_000L)
        // The result posts into the room, whose next round settles the row from the run.
        val settled = rig.awaitValue(timeoutMs = 30_000, what = { "the row never settled" }) {
            rig.drive { rig.koin.get<RoomTaskStore>().find(row) }?.takeIf { it.status == RoomTaskEntity.Status.DONE.wire }
        }
        assertEquals("Open 9 to 5.", settled.result)
        assertEquals(SubAgentStatus.SUCCEEDED, rig.koin.get<SubAgentRegistry>().get(ok.run.id)!!.status)
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `outside a crew chat with a board, or for work it may not take, nothing is claimed and nothing starts`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, *spares())
        val oneToOne = chat(rig, RoomMode.NONE, null)
        val talkOnly = chat(rig, RoomMode.OPEN_FLOOR, RoomKind.SOCIAL)
        val work = chat(rig, RoomMode.OPEN_FLOOR, RoomKind.WORK)
        val free = addRow(rig, work, "Find the hours")
        val held = addRow(rig, work, "Book it")
        rig.drive { rig.koin.get<RoomTaskStore>().claim(held, rex.id.toString()) }

        assertEquals("not_a_crew_chat", (handOff(rig, oneToOne, "anything") as SubAgentEngine.BoardResult.Reject).error)
        assertEquals("not_a_crew_chat", (handOff(rig, talkOnly, "anything") as SubAgentEngine.BoardResult.Reject).error)
        assertEquals("unknown_task", (handOff(rig, work, "ffffff") as SubAgentEngine.BoardResult.Reject).error)
        assertEquals("not_claimable", (handOff(rig, work, held) as SubAgentEngine.BoardResult.Reject).error)
        // The engine refuses the run (an agent nobody has): the claim it made goes back.
        assertEquals("invalid_agent", (handOff(rig, work, free, agent = "Ghost") as SubAgentEngine.BoardResult.Reject).error)
        val back = rig.drive { rig.koin.get<RoomTaskStore>().find(free) }!!
        assertEquals(RoomTaskEntity.Status.OPEN.wire, back.status)
        assertNull(back.runId)
        assertTrue("nothing started", rig.koin.get<SubAgentRegistry>().list(activeOnly = false).isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the tool takes task_id for one helper, never with a team, and its answer names the claimed item`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Open 9 to 5."), *spares())
        val id = chat(rig, RoomMode.OPEN_FLOOR, RoomKind.WORK)
        val row = addRow(rig, id, "Find the hours")
        val tool = subagentDispatchTool(
            rig.koin.get(),
            ToolInvocationContext(callerAssistantId = host(rig, id), callerConversationId = id.toString()),
        )
        fun call(args: String): kotlinx.serialization.json.JsonObject = rig.drive(timeoutMs = 30_000) {
            val text = tool.execute(Json.parseToJsonElement(args)).joinToString("") { (it as? UIMessagePart.Text)?.text.orEmpty() }
            Json.parseToJsonElement(text).jsonObject
        }

        val team = call("""{"task_id":"${RoomTaskFlow.shortId(row)}","tasks":[{"task":"a"},{"task":"b"}]}""")
        assertEquals("invalid_task_id", team["error"]!!.jsonPrimitive.content)
        val ok = call("""{"task":"Find the hours","task_id":"${RoomTaskFlow.shortId(row)}"}""")
        assertEquals(row, ok["task_id"]!!.jsonPrimitive.content)
        assertEquals("true", ok["claimed"]!!.jsonPrimitive.content)
        assertEquals("the claim is part of a dispatch", "dispatched", ok["effect"]!!.jsonPrimitive.content)
        assertTrue(tool.parameters()!!.toString().contains("task_id"))
        rig.awaitValue(timeoutMs = 30_000, what = { "the row never settled" }) {
            rig.drive { rig.koin.get<RoomTaskStore>().find(row) }?.takeIf { it.status == RoomTaskEntity.Status.DONE.wire }
        }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
