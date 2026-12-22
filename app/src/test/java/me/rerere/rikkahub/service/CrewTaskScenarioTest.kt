package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.room.TeamItem
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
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
import kotlin.uuid.Uuid

/**
 * B7a, CT-1 and CT-2: the crew task driver in the real engine (none of its scenarios had a rig
 * test). The lead and Rex each answer from their own model's script, so the app's own side calls
 * (title, memory) never take a member's line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewTaskScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val leadModel = Model(modelId = LEAD, displayName = "Lead model", abilities = listOf(ModelAbility.TOOL))
    private val rexModel = Model(modelId = REX, displayName = "Rex model", abilities = listOf(ModelAbility.TOOL))
    private val rex = Assistant(name = "Rex", roomRole = "looks things up", chatModelId = rexModel.id)
    private val vera = Assistant(name = "Vera", roomRole = "books things")

    /** The current assistant leads, as Marianne on the lead model; Rex and Vera exist, Vera is not in the room. */
    private fun crewRig(): ChatEngineRig {
        val made = ChatEngineRig { s ->
            val provider = s.providers.single() as ProviderSetting.OpenAI
            s.copy(
                providers = listOf(provider.copy(models = provider.models + leadModel + rexModel)),
                assistants = s.assistants.map {
                    if (it.id == s.assistantId) it.copy(name = "Marianne", chatModelId = leadModel.id) else it
                } + rex + vera,
            )
        }.also { rig = it }
        // Board ids the scripts can cite: the n-th item's short id is "${n}a1b2c".
        var n = 0
        made.koin.loadModules(
            listOf(module { single { RoomTaskStore(get(), newId = { n++; "${n}a1b2c3d-0000-4000-8000-000000000000" }) } }),
            allowOverride = true,
        )
        return made
    }

    private fun spares(n: Int = 12) = Array(n) { reply("[]") }

    private fun workRoom(rig: ChatEngineRig): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(rex.id),
                    roomConfig = c.roomConfig.copy(kind = RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun checksBy(rig: ChatEngineRig, model: String) =
        rig.provider.requests.count { r -> r.modelId == model && r.messages.any { it.toText().contains("## Team task: check") } }

    @Test
    fun `CT-1 a crew task plans, works, checks, is reviewed and answered, and its check is a turn`() {
        val rig = crewRig()
        rig.provider.script(
            LEAD,
            toolCall(
                "plan-1", "room_task",
                """{"action":"plan","items":[{"title":"Find the capital of France","assignee":"Rex","goal":"one city","done_when":"a city is named","kind":"read"}]}""",
            ),
            reply("Rex looks it up."),
            reply("DONE"),
            reply("Paris is the capital of France [#1a1b2c]."),
            *spares(),
        )
        rig.provider.script(
            REX,
            toolCall("done-1", "room_task", """{"action":"complete","task_id":"1a1b2c","result":"Paris"}"""),
            reply("Found it: Paris."),
            reply("ALL OK"),
            *spares(),
        )
        rig.provider.script(MODEL_ID, *spares())
        val id = workRoom(rig)

        rig.send(id, "Crew task: find the capital of France")
        val done = rig.awaitState(id, timeoutMs = 30_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val task = done.roomConfig.teamTask!!
        assertEquals("one work turn and one check", 2, task.turnsUsed)
        assertTrue("reviewed once by Rex", task.reviewed)
        val plan = rig.provider.requests.first { it.modelId == LEAD }.messages.joinToString("\n") { it.toText() }
        assertTrue("the plan is made with the board's rules, though nothing is on it yet: $plan", plan.contains("Team work lives on the board"))
        val row = rig.drive { rig.koin.get<RoomTaskStore>().read(id.toString()) }.single()
        assertEquals(RoomTaskEntity.Status.DONE.wire, row.status)
        assertEquals("Paris", row.result)
        assertEquals(1, checksBy(rig, LEAD))
        val answer = done.currentMessages.single { it.toText().startsWith("Paris is the capital") }
        val report = answer.annotations.filterIsInstance<UIMessageAnnotation.TeamReport>().single()
        assertEquals(task.id, report.taskId)
        assertEquals(listOf("1a1b2c"), report.proofs.map { it.ref })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-2 an item held by a member who left is blocked, counts a stall and goes to the owner`() {
        val rig = crewRig()
        rig.provider.script(LEAD, reply("Waiting on the hotel item."), *spares())
        rig.provider.script(REX, *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = workRoom(rig)
        val host = rig.service.getConversationFlow(id).value.assistantId
        val itemId = rig.drive {
            val store = rig.koin.get<RoomTaskStore>()
            val item = store.add(id.toString(), "Compare hotels", roundId = "t1")!!
            // Vera took it, then left the room; her claim still holds.
            store.claim(item, vera.id.toString(), leaseMs = 45 * 60_000L)
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomConfig = c.roomConfig.copy(
                        teamTask = TeamTaskState(
                            id = "t1",
                            goal = "Book the trip",
                            lead = host.toString(),
                            phase = TeamPhase.ASK_OWNER,
                            resumeTo = TeamPhase.RUNNING,
                            question = RoomTaskFlow.STUCK,
                            items = mapOf(item to TeamItem(assignee = rex.id.toString(), kind = TeamItem.KIND_READ)),
                            startedAtMs = System.currentTimeMillis(),
                        ),
                    ),
                )
            }
            rig.service.persistLiveState(id)
            item
        }

        rig.send(id, "Carry on")
        val asked = rig.awaitState(id, timeoutMs = 30_000) { c ->
            val task = c.roomConfig.teamTask
            task?.phase == TeamPhase.ASK_OWNER && task.question != null && task.question != RoomTaskFlow.STUCK
        }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val task = asked.roomConfig.teamTask!!
        val question = task.question!!
        assertTrue(question, question.contains("held by Vera"))
        assertEquals("the check was spent; the blocked step was not a turn", 1, task.turnsUsed)
        val row = rig.drive { rig.koin.get<RoomTaskStore>().find(itemId) }!!
        assertEquals(RoomTaskEntity.Status.BLOCKED.wire, row.status)
        assertNull("nobody holds it now", row.ownerMember)
        assertTrue("at most two checks, not a loop: ${checksBy(rig, LEAD)}", checksBy(rig, LEAD) <= 2)
        assertEquals("Rex never got the item", 0, rig.provider.requests.count { it.modelId == REX })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an item a delegated run still works on is busy, not blocked, so the run's result can still settle it`() {
        val rig = crewRig()
        rig.provider.script(LEAD, reply("Waiting on the reviews."), reply("Still waiting."), *spares())
        rig.provider.script(REX, *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = workRoom(rig)
        val host = rig.service.getConversationFlow(id).value.assistantId
        val itemId = rig.drive {
            val store = rig.koin.get<RoomTaskStore>()
            val item = store.add(id.toString(), "Read the reviews", roundId = "t1")!!
            // Vera handed it to a helper run (subagent_dispatch with task_id), then left the room; the run goes on.
            store.claimForRun(item, vera.id.toString(), "run-in-flight")
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomConfig = c.roomConfig.copy(
                        teamTask = TeamTaskState(
                            id = "t1",
                            goal = "Pick a hotel",
                            lead = host.toString(),
                            phase = TeamPhase.ASK_OWNER,
                            resumeTo = TeamPhase.RUNNING,
                            question = WAITING,
                            items = mapOf(item to TeamItem(assignee = rex.id.toString(), kind = TeamItem.KIND_READ)),
                            startedAtMs = System.currentTimeMillis(),
                        ),
                    ),
                )
            }
            rig.service.persistLiveState(id)
            item
        }

        rig.send(id, "Carry on")
        rig.awaitState(id, timeoutMs = 30_000) { c ->
            val task = c.roomConfig.teamTask
            task?.phase == TeamPhase.ASK_OWNER && task.question != null && task.question != WAITING
        }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val store = rig.koin.get<RoomTaskStore>()
        val row = rig.drive { store.find(itemId) }!!
        assertEquals("it waits for the run, not a loop of checks", RoomTaskFlow.RUNS_WORKING, rig.service.getConversationFlow(id).value.roomConfig.teamTask!!.question)
        assertEquals("still the run's", RoomTaskEntity.Status.CLAIMED.wire, row.status)
        assertEquals("run-in-flight", row.runId)
        assertEquals(vera.id.toString(), row.ownerMember)
        assertTrue("at most two checks: ${checksBy(rig, LEAD)}", checksBy(rig, LEAD) <= 2)
        assertEquals("Rex never got the item", 0, rig.provider.requests.count { it.modelId == REX })
        assertFalse("the board itself refuses to block it", rig.drive { store.blockUnstartable(itemId, "x") })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        const val WAITING = "Shall the team go on?"
        const val LEAD = "lead-model"
        const val REX = "rex-model"
    }
}
