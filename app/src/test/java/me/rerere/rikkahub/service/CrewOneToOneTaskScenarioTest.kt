package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.ai.tools.CrewNotes
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.room.RoomAside
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.room.TeamPhase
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B7b, CT-6: a crew task in a one-to-one chat with a lead (design §2.3). The chat stays a 1:1; the
 * lead's cue reaches its request (a 1:1 turn has no room context, so it rides the turn's input);
 * the seat's read item runs as its helper in a chat of its own, claimed for the run and settled
 * from it with the run's proof; the act item is the lead's own visible turn; the seat reviews as a
 * helper; the lead answers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewOneToOneTaskScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val leadModel = Model(modelId = LEAD, displayName = "Lead model", abilities = listOf(ModelAbility.TOOL))
    private val scoutModel = Model(modelId = SCOUT, displayName = "Scout model", abilities = listOf(ModelAbility.TOOL))

    /** The crew member, as B7a's migration makes one: its own assistant in the hidden group, memory off. */
    private val scout = Assistant(
        name = "Scout",
        roomRole = "looks things up",
        chatModelId = scoutModel.id,
        tags = listOf(CREW_MEMBERS_TAG_ID),
        enableMemory = false,
    )
    private val seat = SubAgentProfile(name = "Scout", description = "looks things up", linkedAssistantId = scout.id)

    /** A read the helper proves its work with (READ_ONLY, so a helper may run it unattended). */
    private val clock = Tool(name = "get_time_info", description = "test tool", execute = { listOf(UIMessagePart.Text("""{"time":"10:00"}""")) })

    private fun crewRig(seats: List<SubAgentProfile> = listOf(seat)): ChatEngineRig {
        val made = ChatEngineRig(listOf(clock)) { s ->
            val provider = s.providers.single() as ProviderSetting.OpenAI
            s.copy(
                providers = listOf(provider.copy(models = provider.models + leadModel + scoutModel)),
                assistants = s.assistants.map {
                    if (it.id == s.assistantId) it.copy(name = "Marianne", chatModelId = leadModel.id, subAgents = seats) else it
                } + scout,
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

    private fun streamed(rig: ChatEngineRig, model: String) = rig.provider.requests.filter { it.streamed && it.modelId == model }

    @Test
    fun `CT-6 a crew task in a one-to-one chat, helper reads, the lead's own act turn, a helper review, one answer`() {
        val rig = crewRig()
        rig.provider.script(
            LEAD,
            toolCall(
                "plan-1", "room_task",
                """{"action":"plan","items":[""" +
                    """{"title":"Find the museum's hours","assignee":"Scout","goal":"opening hours","done_when":"hours are named","kind":"read"},""" +
                    // An act item for the seat: in a 1:1 every visible turn is the lead's (§13).
                    """{"title":"Write the hours down","assignee":"Scout","goal":"a note","done_when":"it is written","kind":"act"}]}""",
            ),
            reply("Scout looks it up; I write it down."),
            reply("Next: the note."),
            toolCall("done-2", "room_task", """{"action":"complete","task_id":"2a1b2c","result":"Noted: 9 to 5"}"""),
            reply("Written down."),
            reply("DONE"),
            reply("The museum opens 9 to 5 [#1a1b2c], and it is noted [#2a1b2c]."),
            *spares(),
        )
        rig.provider.script(
            SCOUT,
            toolCall("t-1", "get_time_info", "{}"),
            reply("Open 9 to 5."),
            reply("ALL OK"),
            *spares(),
        )
        rig.provider.script(MODEL_ID, *spares())
        val id = rig.newChat()

        rig.send(id, "Crew task: find the museum's hours and note them")
        val done = rig.awaitState(id, timeoutMs = 60_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the chat stays a one-to-one chat", RoomMode.NONE, done.roomMode)
        assertTrue(done.participants.isEmpty())
        val task = done.roomConfig.teamTask!!
        assertTrue("a task begun now may run helpers", task.helpers)
        assertEquals("the seat reviewed it, as a helper", "ALL OK", task.reviewNotes)
        // The cue reached the lead's request in a 1:1 (§2.3's open question).
        val plan = streamed(rig, LEAD).first().messages.joinToString("\n") { it.toText() }
        assertTrue(plan, plan.contains("## Team task: plan (you lead)"))
        assertTrue(plan, plan.contains("kind=act items are yours"))
        // Roles alternate in every request the lead got (llama.cpp's templates refuse two user turns
        // in a row): the cue and the helpers' record join the user turn before them, in order.
        streamed(rig, LEAD).forEach { request ->
            request.messages.zipWithNext().forEach { (a, b) ->
                assertFalse(request.messages.map { it.role }.toString(), a.role == MessageRole.USER && b.role == MessageRole.USER)
            }
        }
        val asked = streamed(rig, LEAD).first().messages.last { it.role == MessageRole.USER }.toText()
        assertTrue(asked, asked.indexOf("Crew task: find the museum's hours") in 0 until asked.indexOf("## Team task: plan (you lead)"))

        val store = rig.koin.get<RoomTaskStore>()
        val rows = rig.drive { store.read(id.toString()) }.associateBy { RoomTaskFlow.shortId(it.id) }
        val read = rows.getValue("1a1b2c")
        assertEquals(RoomTaskEntity.Status.DONE.wire, read.status)
        assertEquals("Open 9 to 5.", read.result)
        val runId = checkNotNull(read.runId) { "the row names its helper run" }
        val item = task.items.getValue(read.id)
        assertEquals("the item knows its run", runId, item.runId)
        assertEquals(listOf(RoomTaskFlow.RUN_EVIDENCE_PREFIX + runId), item.evidence)
        assertEquals(listOf("get_time_info"), item.proofTools)
        val run = rig.koin.get<SubAgentRegistry>().get(runId)!!
        assertEquals(SubAgentStatus.SUCCEEDED, run.status)
        assertTrue("the helper worked in a chat of its own", run.childConversationId != null && run.childConversationId != id.toString())
        assertFalse("nothing of the helper's is in the chat", done.currentMessages.any { it.speakerId == scout.id || it.toText() == "Open 9 to 5." })
        assertEquals(RoomTaskEntity.Status.DONE.wire, rows.getValue("2a1b2c").status)
        assertEquals("the act item was the lead's own turn", null, rows.getValue("2a1b2c").runId)
        assertEquals("the lead did the seat's act item", done.assistantId.toString(), rows.getValue("2a1b2c").ownerMember)
        assertTrue(
            "the review ran as a helper",
            rig.koin.get<SubAgentRegistry>().list(activeOnly = false).any { it.teamId?.endsWith(":review") == true && it.status == SubAgentStatus.SUCCEEDED },
        )

        // C1: the helpers' words came in through the board; a hidden record of them is outside text
        // for every later check, and starts no round.
        val records = done.currentMessages.filter { it.appOrigin == CrewNotes.CREW_RESULTS_ORIGIN }
        assertEquals("the item's helper and the review", 2, records.size)
        assertEquals("Open 9 to 5.", records.first().parts.filterIsInstance<UIMessagePart.SubAgentResult>().single().result)
        assertTrue(records.all { it.role == MessageRole.USER && !RoomAside.opensRound(it) })
        assertEquals("subagent_dispatch", ShellRisk.untrustedSourceInChat(done.currentMessages))
        val answer = done.currentMessages.single { it.role == MessageRole.ASSISTANT && it.toText().startsWith("The museum opens") }
        val report = answer.annotations.filterIsInstance<UIMessageAnnotation.TeamReport>().single()
        assertEquals(listOf("1a1b2c" to "verified", "2a1b2c" to "unverified"), report.proofs.map { it.ref to it.verdict })
        assertEquals("two helper turns and one review, all as helpers", 3, streamed(rig, SCOUT).size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-6 a lead with no working seat answers 'Crew task' as an ordinary message`() {
        val rig = crewRig(seats = listOf(seat.copy(enabled = false)))
        rig.provider.script(LEAD, reply("Sure, here is a plan for the hours."), *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = rig.newChat()

        rig.send(id, "Crew task: find the museum's hours")
        val live = rig.awaitState(id, timeoutMs = 15_000) { c -> c.currentMessages.any { it.toText() == "Sure, here is a plan for the hours." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("no task started", null, live.roomConfig.teamTask)
        assertFalse(streamed(rig, LEAD).first().messages.any { it.toText().contains("## Team task") })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    /** One read item for Scout as a helper, Scout's review as a helper, the lead's answer. */
    /** One small task's replies; [spareCount] spare replies follow (none when another task's replies come next). */
    private fun scriptSmallTask(rig: ChatEngineRig, spareCount: Int = 12) {
        rig.provider.script(
            LEAD,
            toolCall("plan-1", "room_task", """{"action":"plan","items":[{"title":"Find the museum's hours","assignee":"Scout","kind":"read"}]}"""),
            reply("Scout has it."),
            reply("DONE"),
            reply("Open 9 to 5 [#1a1b2c]."),
            *spares(spareCount),
        )
        rig.provider.script(SCOUT, toolCall("t-1", "get_time_info", "{}"), reply("Open 9 to 5."), reply("ALL OK"), *spares(spareCount))
        rig.provider.script(MODEL_ID, *spares())
    }

    private fun helperRuns(rig: ChatEngineRig) =
        rig.koin.get<SubAgentRegistry>().list(activeOnly = false).filter { it.teamId?.startsWith("crewtask:") == true && it.teamId?.endsWith(":review") != true }

    @Test
    fun `CT-6 a one-to-one chat has no crew daily limit`() {
        val rig = crewRig()
        scriptSmallTask(rig)
        val id = rig.newChat()
        val today = java.time.LocalDate.now().toString()
        rig.drive {
            // Its stored config says "over today's limit": that is a crew chat's rule, not a 1:1's.
            rig.service.updateConversationState(id) { c ->
                c.copy(roomConfig = c.roomConfig.withCap(0.0001).copy(spend = me.rerere.rikkahub.room.RoomSpend(day = today, tokens = 1_000, unpricedTokens = 1_000)))
            }
        }

        rig.send(id, "Crew task: find the museum's hours")
        val done = rig.awaitState(id, timeoutMs = 60_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(null, done.roomConfig.teamTask!!.question)
        assertEquals(1, helperRuns(rig).size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-6 naming a seat in the goal does not make it the lead of a one-to-one chat`() {
        val rig = crewRig()
        scriptSmallTask(rig)
        val id = rig.newChat()

        rig.send(id, "Crew task: have @Scout find the museum's hours")
        val done = rig.awaitState(id, timeoutMs = 60_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(done.assistantId.toString(), done.roomConfig.teamTask!!.lead)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-6 'Crew task' is his consent for a seat he keeps to himself`() {
        val rig = crewRig(seats = listOf(seat.copy(autoDelegate = false)))
        scriptSmallTask(rig)
        val id = rig.newChat()

        rig.send(id, "Crew task: find the museum's hours")
        val done = rig.awaitState(id, timeoutMs = 60_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the only-when-named seat worked as a helper", SubAgentStatus.SUCCEEDED, helperRuns(rig).single().status)
        // B7 fix round: the goal never named it, so it does not review on its own say-so.
        assertTrue(rig.koin.get<SubAgentRegistry>().list(activeOnly = false).none { it.teamId?.endsWith(":review") == true })
        assertEquals(null, done.roomConfig.teamTask!!.reviewNotes)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `CT-6 his message to a paused task gets an ordinary answer, a 1-1 has no card to ask 'task or chat' on`() {
        val rig = crewRig()
        rig.provider.script(LEAD, reply("It is ten o'clock."), *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = rig.newChat()
        val lead = rig.service.getConversationFlow(id).value.assistantId
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomConfig = c.roomConfig.copy(
                        // Paused by his own message: no question waits.
                        teamTask = RoomTaskFlow.start("find the hours", lead, "t1", System.currentTimeMillis())
                            .copy(phase = TeamPhase.ASK_OWNER, resumeTo = TeamPhase.RUNNING),
                    ),
                )
            }
        }

        rig.send(id, "what time is it?")
        val live = rig.awaitState(id, timeoutMs = 15_000) { c -> c.currentMessages.any { it.toText() == "It is ten o'clock." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("nothing held back", null, live.roomConfig.teamTask!!.chatOrTask)
        assertEquals("the task still waits for him", TeamPhase.ASK_OWNER, live.roomConfig.teamTask!!.phase)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `B7 fix - a task whose lead has no crew left ends, and the chat says so`() {
        val rig = crewRig(seats = listOf(seat.copy(enabled = false)))
        rig.provider.script(LEAD, *spares())
        rig.provider.script(MODEL_ID, *spares())
        val id = rig.newChat()
        val lead = rig.service.getConversationFlow(id).value.assistantId
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomConfig = c.roomConfig.copy(teamTask = RoomTaskFlow.start("find the hours", lead, "t1", System.currentTimeMillis()).copy(phase = TeamPhase.RUNNING)))
            }
        }

        rig.send(id, "Carry on")
        val ended = rig.awaitState(id, timeoutMs = 15_000) { it.roomConfig.teamTask?.phase == TeamPhase.CANCELLED }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue(ended.currentMessages.last().toText().startsWith("The crew task ended: Marianne has no crew members left"))
        assertTrue("no model was asked", streamed(rig, LEAD).isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `B7 fix - asking 'Crew task' again in a 1-1 runs a new crew task, as a send does`() {
        val rig = crewRig()
        scriptSmallTask(rig, spareCount = 0)
        scriptSmallTask(rig)
        val id = rig.newChat()

        rig.send(id, "Crew task: find the museum's hours")
        val first = rig.awaitState(id, timeoutMs = 60_000) { it.roomConfig.teamTask?.phase == TeamPhase.DONE }
        rig.awaitIdle(id, timeoutMs = 10_000)
        val asked = first.currentMessages.first { it.role == MessageRole.USER && it.toText().startsWith("Crew task:") }
        val firstTask = first.roomConfig.teamTask!!.id

        rig.drive { rig.service.regenerateAtMessage(id, asked) }
        val second = rig.awaitState(id, timeoutMs = 60_000) { c ->
            c.roomConfig.teamTask?.let { it.id != firstTask && it.phase == TeamPhase.DONE } == true
        }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue(second.roomConfig.teamTask!!.helpers)
        assertEquals("two runs of the item's helper", 2, helperRuns(rig).size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        const val LEAD = "lead-model"
        const val SCOUT = "scout-model"
    }
}
