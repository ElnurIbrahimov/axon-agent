package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Team tasks: the flow's rules, the plan action, short ids and the proof of the answer. */
class RoomTeamTaskTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val roster = listOf(marianne, rex, juno)
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")

    private fun row(id: String, status: RoomTaskEntity.Status, title: String = "item $id", result: String? = null) = RoomTaskEntity(
        id = id,
        conversationId = "c",
        roundId = "t1",
        title = title,
        detail = null,
        ownerMember = null,
        status = status.wire,
        createdBy = null,
        createdAtMs = 0,
        updatedAtMs = 0,
        result = result,
    )

    private fun state(vararg items: Pair<String, TeamItem>, phase: TeamPhase = TeamPhase.RUNNING) =
        RoomTaskFlow.start("plan the weekend", marianne, "t1", 0).copy(phase = phase, items = linkedMapOf(*items))

    private fun read(who: Uuid) = TeamItem(assignee = who.toString(), kind = TeamItem.KIND_READ)
    private fun act(who: Uuid) = TeamItem(assignee = who.toString(), kind = TeamItem.KIND_ACT)

    // ---- starting ----

    @Test
    fun `a team task starts from the owner's line, in English or Chinese`() {
        assertEquals("plan the weekend", RoomTaskFlow.goalOf("Team task: plan the weekend"))
        assertEquals("compare hotels", RoomTaskFlow.goalOf("  team task - compare hotels"))
        assertEquals("订酒店", RoomTaskFlow.goalOf("团队任务：订酒店"))
        assertNull(RoomTaskFlow.goalOf("what about a team task tomorrow?"))
        assertEquals("compare three hotels", RoomTaskFlow.proposalIn("Good idea.\nTEAM TASK: compare three hotels"))
        assertNull(RoomTaskFlow.proposalIn("we could do a team task"))
    }

    // ---- what runs ----

    @Test
    fun `reads run together with different workers, an action runs alone`() {
        val s = state("i1" to read(rex), "i2" to read(juno), "i3" to read(rex), "i4" to act(marianne))
        val board = listOf(row("i1", RoomTaskEntity.Status.OPEN), row("i2", RoomTaskEntity.Status.OPEN), row("i3", RoomTaskEntity.Status.OPEN), row("i4", RoomTaskEntity.Status.OPEN))
        assertEquals(listOf("i1", "i2"), RoomTaskFlow.batch(s, board, roster))
        val actFirst = state("i4" to act(marianne), "i1" to read(rex))
        assertEquals(listOf("i4"), RoomTaskFlow.batch(actFirst, board, roster))
        val noTurns = s.copy(turnsUsed = RoomTaskFlow.TURN_CAP)
        assertTrue(RoomTaskFlow.batch(noTurns, board, roster).isEmpty())
        assertEquals(TeamStep.Lead(marianne, TeamPhase.CHECK), RoomTaskFlow.next(noTurns, board, roster))
    }

    @Test
    fun `an assignee who left the room hands the item to the lead`() {
        val gone = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
        val s = state("i1" to read(gone))
        assertEquals(marianne, RoomTaskFlow.workerOf(s, "i1", roster))
    }

    // ---- moving on ----

    @Test
    fun `no plan, or a question, waits for the owner`() {
        val planning = state(phase = TeamPhase.PLANNING)
        val noPlan = RoomTaskFlow.afterPlan(planning, question = null)
        assertEquals(TeamPhase.ASK_OWNER, noPlan.phase)
        assertEquals(TeamPhase.PLANNING, noPlan.resumeTo)
        val asked = RoomTaskFlow.afterPlan(planning, question = "Which city?")
        assertEquals("Which city?", asked.question)
        val planned = RoomTaskFlow.afterPlan(planning.copy(items = mapOf("i1" to read(rex))), question = null)
        assertEquals(TeamPhase.RUNNING, planned.phase)
    }

    @Test
    fun `done work is reviewed once by a colleague, then the lead answers`() {
        val s = state("i1" to read(rex), phase = TeamPhase.CHECK)
        val done = listOf(row("i1", RoomTaskEntity.Status.DONE))
        val reviewed = RoomTaskFlow.afterCheck(s, done, roster, text = "DONE", question = null, replanned = false)
        assertEquals(TeamPhase.REVIEW, reviewed.phase)
        val step = RoomTaskFlow.next(reviewed, done, roster)
        assertTrue(step is TeamStep.Review && step.member != marianne)
        val afterReview = RoomTaskFlow.afterReview(reviewed, "#i1 ok")
        assertEquals(TeamPhase.FINAL, afterReview.phase)
        val again = RoomTaskFlow.afterCheck(afterReview.copy(phase = TeamPhase.CHECK), done, roster, "DONE", null, false)
        assertEquals("one review only", TeamPhase.FINAL, again.phase)
        assertEquals(TeamPhase.FINAL, RoomTaskFlow.afterCheck(s, done, listOf(marianne), "DONE", null, false).phase)
    }

    @Test
    fun `stalls and spent turns go to the owner, who can give more`() {
        val s = state("i1" to read(rex), phase = TeamPhase.CHECK)
        val open = listOf(row("i1", RoomTaskEntity.Status.OPEN))
        assertEquals(TeamPhase.RUNNING, RoomTaskFlow.afterCheck(s, open, roster, "keep going", null, false).phase)
        val stuck = RoomTaskFlow.afterCheck(s.copy(stalls = RoomTaskFlow.STALL_LIMIT), open, roster, "hmm", null, false)
        assertEquals(TeamPhase.ASK_OWNER, stuck.phase)
        val spent = RoomTaskFlow.afterCheck(s.copy(turnsUsed = RoomTaskFlow.TURN_CAP), open, roster, "hmm", null, false)
        assertEquals(RoomTaskFlow.OUT_OF_TURNS, spent.question)
        val carried = RoomTaskFlow.ownerAnswered(spent)
        assertEquals(TeamPhase.RUNNING, carried.phase)
        assertEquals(RoomTaskFlow.TURN_CAP + RoomTaskFlow.OWNER_EXTRA_TURNS, carried.turnCap)
        val worked = RoomTaskFlow.afterWork(s.copy(phase = TeamPhase.RUNNING), open, doneBefore = 0, ran = 1)
        assertEquals(1, worked.stalls)
        assertEquals(1, worked.turnsUsed)
    }

    @Test
    fun `the owner's message pauses a running task where it is`() {
        val running = state("i1" to read(rex))
        val paused = RoomTaskFlow.pausedByOwner(running)
        assertEquals(TeamPhase.ASK_OWNER, paused.phase)
        assertNull(paused.question)
        assertEquals(TeamPhase.RUNNING, RoomTaskFlow.ownerAnswered(paused).phase)
    }

    // ---- proof ----

    @Test
    fun `cited items are verified only when done with a tool result`() {
        val s = state(
            "a1b2c3d4-0000-0000-0000-000000000001" to read(rex).copy(evidence = listOf("call_1"), proofTools = listOf("search_web")),
            "b1b2c3d4-0000-0000-0000-000000000002" to read(juno),
            "c1b2c3d4-0000-0000-0000-000000000003" to read(juno),
        )
        val board = listOf(
            row("a1b2c3d4-0000-0000-0000-000000000001", RoomTaskEntity.Status.DONE),
            row("b1b2c3d4-0000-0000-0000-000000000002", RoomTaskEntity.Status.DONE),
            row("c1b2c3d4-0000-0000-0000-000000000003", RoomTaskEntity.Status.OPEN),
        )
        val proofs = RoomTaskFlow.proofs("Open 9-18 [#a1b2c3]. Cheap [#b1b2c3]. Booked [#c1b2c3]. Also [#ffffff].", s, board, names)
        assertEquals(
            listOf(TeamProof.Verdict.VERIFIED, TeamProof.Verdict.UNVERIFIED, TeamProof.Verdict.NOT_DONE, TeamProof.Verdict.UNKNOWN),
            proofs.map { it.verdict },
        )
        assertEquals("Rex", proofs[0].by)
        assertTrue(RoomTaskFlow.renderBoard(s, board, names).contains("#a1b2c3 done ✓"))
    }

    // ---- the plan action ----

    private val dao = RoomTaskFakeDao()
    private var n = 0
    private val store = RoomTaskStore(dao = dao, nowMs = { 1_000L }, newId = { n++; "e${n}e00000-0000-0000-0000-000000000000" })
    private var team: TeamTaskState? = RoomTaskFlow.start("plan the weekend", marianne, "t1", 0)

    private fun tools(member: Uuid) = createRoomTools(
        store = store,
        invocation = ToolInvocationContext(callerAssistantId = member.toString(), callerConversationId = "c"),
        memberNames = names.mapKeys { it.key.toString() },
        team = RoomTeamAccess(read = { team }, update = { f -> team = team?.let(f) }, roster = roster.map { it.toString() }),
    )

    private suspend fun call(member: Uuid, args: String): kotlinx.serialization.json.JsonObject {
        val tool = tools(member).first { it.name == "room_task" }
        val text = tool.execute(Json.parseToJsonElement(args).jsonObject).joinToString("") { (it as? UIMessagePart.Text)?.text.orEmpty() }
        return Json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun `only the lead plans, items get workers and kinds, and short ids work`() = runBlocking {
        val refused = call(rex, """{"action":"plan","items":[{"title":"x"}]}""")
        assertTrue(refused["error"]!!.jsonPrimitive.content.startsWith("lead_only"))
        val planned = call(
            marianne,
            """{"action":"plan","items":[{"title":"Find hotels","assignee":"rex","kind":"read","done_when":"3 options"},{"title":"Book it","assignee":"@Juno","kind":"act"},{"title":"Ask a stranger","assignee":"Bob"}]}""",
        )
        assertEquals("true", planned["ok"]!!.jsonPrimitive.content)
        val shown = planned["items"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Rex", "Juno", "Marianne"), shown.map { it["assignee"]!!.jsonPrimitive.content })
        val items = team!!.items.values.toList()
        assertEquals(listOf(TeamItem.KIND_READ, TeamItem.KIND_ACT, TeamItem.KIND_READ), items.map { it.kind })
        assertEquals("3 options", items[0].doneWhen)
        // Rex completes his item by its short id, citing a tool call.
        val first = team!!.items.keys.first()
        store.claim(first, rex.toString())
        val completed = call(rex, """{"action":"complete","task_id":"#${RoomTaskFlow.shortId(first)}","result":"3 found","evidence":["call_9"]}""")
        assertEquals("true", completed["ok"]!!.jsonPrimitive.content)
        assertEquals(listOf("call_9"), team!!.items[first]!!.evidence)
    }

    @Test
    fun `a list number is not a short id, and a lead stopped mid-plan keeps its plan`() = runBlocking {
        call(marianne, """{"action":"plan","items":[{"title":"Find hotels","assignee":"Rex"}]}""")
        assertEquals("1", store.resolveId("c", "1"))
        assertEquals(team!!.items.keys.first(), store.resolveId("c", "#e1e000"))
        val waiting = team!!.copy(phase = TeamPhase.ASK_OWNER, resumeTo = TeamPhase.PLANNING, question = "x")
        assertEquals(TeamPhase.RUNNING, RoomTaskFlow.ownerAnswered(waiting).phase)
        team = waiting
        assertEquals("true", call(marianne, """{"action":"plan","items":[{"title":"One more"}]}""")["ok"]!!.jsonPrimitive.content)
        val empty = call(marianne, """{"action":"plan","drop_ids":["e1e000"],"items":[]}""")
        assertTrue(empty["error"]!!.jsonPrimitive.content.startsWith("items_required"))
        assertEquals("a refused plan drops nothing", RoomTaskEntity.Status.OPEN.wire, store.find(team!!.items.keys.first())!!.status)
    }

    @Test
    fun `a replan in the check spends the one replan`() = runBlocking {
        team = team!!.copy(phase = TeamPhase.CHECK)
        assertEquals("true", call(marianne, """{"action":"plan","items":[{"title":"Try again","assignee":"Rex"}]}""")["ok"]!!.jsonPrimitive.content)
        assertEquals(0, team!!.replansLeft)
        val second = call(marianne, """{"action":"plan","items":[{"title":"Once more"}]}""")
        assertTrue(second["error"]!!.jsonPrimitive.content.startsWith("no_replans_left"))
        assertFalse(call(rex, """{"action":"plan","items":[]}""")["ok"]!!.jsonPrimitive.content.toBoolean())
    }
}
