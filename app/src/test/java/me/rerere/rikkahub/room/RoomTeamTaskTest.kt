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

    @Test
    fun `B7 - a crew task starts from 'Crew task', and starts with helpers on`() {
        assertEquals("plan the weekend", RoomTaskFlow.goalOf("Crew task: plan the weekend"))
        assertEquals("compare hotels", RoomTaskFlow.goalOf("  crew task - compare hotels"))
        assertEquals("plan the weekend", RoomTaskFlow.goalOf(RoomTaskFlow.STARTER + "plan the weekend"))
        assertEquals("Crew task: ", RoomTaskFlow.STARTER)
        assertEquals("compare three hotels", RoomTaskFlow.proposalIn("Good idea.\nCREW TASK: compare three hotels"))
        assertNull(RoomTaskFlow.goalOf("what about a crew task tomorrow?"))
        assertTrue("a task begun now may run helpers", RoomTaskFlow.start("x", marianne, "t1", 0).helpers)
    }

    @Test
    fun `B7 - only an explicit read item of a seat, in a helpers task with the owner there, runs as a helper`() {
        val seats = setOf(rex.toString())
        val s = state(
            "r" to read(rex),
            "a" to act(rex),
            "l" to read(marianne),
        )
        assertTrue(RoomTaskFlow.runsAsHelper(s, "r", seats, present = true))
        assertFalse("an act item is attended", RoomTaskFlow.runsAsHelper(s, "a", seats, present = true))
        assertFalse("the lead is no seat", RoomTaskFlow.runsAsHelper(s, "l", seats, present = true))
        assertFalse("someone else's turn, or an unattended one", RoomTaskFlow.runsAsHelper(s, "r", seats, present = false))
        assertFalse("a task stored before B7 stays attended", RoomTaskFlow.runsAsHelper(s.copy(helpers = false), "r", seats, present = true))
        assertFalse("an unknown item", RoomTaskFlow.runsAsHelper(s, "zz", seats, present = true))
    }

    @Test
    fun `B7 - a helper item is verified from its run, only when done with a real tool and no unread sources`() {
        val item = read(rex).copy(runId = "run-1", evidence = listOf("old"), proofTools = listOf("old"))
        val verified = RoomTaskFlow.withRunProof(item, done = true, toolsUsed = listOf("search_web", "room_board", "search_web"), citesUnread = false)
        assertEquals(listOf("run:run-1"), verified.evidence)
        assertEquals(listOf("search_web"), verified.proofTools)
        assertTrue("room tools are no proof", RoomTaskFlow.withRunProof(item, true, listOf("room_board"), false).evidence.isEmpty())
        assertTrue("unread sources are no proof", RoomTaskFlow.withRunProof(item, true, listOf("search_web"), true).evidence.isEmpty())
        assertTrue("not done, no proof", RoomTaskFlow.withRunProof(item, false, listOf("search_web"), false).evidence.isEmpty())
        val s = state("a1b2c3d4-0000-0000-0000-000000000001" to verified)
        val proof = RoomTaskFlow.proofs("Open 9-18 [#a1b2c3].", s, listOf(row("a1b2c3d4-0000-0000-0000-000000000001", RoomTaskEntity.Status.DONE)), names).single()
        assertEquals(TeamProof.Verdict.VERIFIED, proof.verdict)
        assertEquals(listOf("search_web"), proof.tools)
    }

    @Test
    fun `B7 fix - an item a run still works on is never picked, and with only such items the task waits for them`() {
        val s = state("a" to read(rex), "b" to read(juno))
        val busy = row("a", RoomTaskEntity.Status.CLAIMED).copy(ownerMember = rex.toString(), runId = "run-1")
        val board = listOf(busy, row("b", RoomTaskEntity.Status.OPEN))
        assertEquals("the busy item is skipped, the free one runs", listOf("b"), RoomTaskFlow.batch(s, board, roster))
        assertEquals(TeamStep.Lead(marianne, TeamPhase.CHECK), RoomTaskFlow.next(s, listOf(busy, row("b", RoomTaskEntity.Status.DONE)), roster))
        val waiting = RoomTaskFlow.afterCheck(
            state("a" to read(rex), "b" to read(juno), phase = TeamPhase.CHECK),
            listOf(busy, row("b", RoomTaskEntity.Status.DONE)),
            roster,
            text = "Waiting.",
            question = null,
            replanned = false,
            checked = true,
        )
        assertEquals(TeamPhase.ASK_OWNER, waiting.phase)
        assertEquals("not a loop of checks while the run works", RoomTaskFlow.RUNS_WORKING, waiting.question)
    }

    @Test
    fun `B7 fix - a review can be left to the lead when nobody may review`() {
        val s = state("a" to read(rex), phase = TeamPhase.REVIEW)
        assertEquals(TeamStep.Review(rex), RoomTaskFlow.next(s, emptyList(), listOf(marianne, rex)))
        assertEquals(TeamStep.Lead(marianne, TeamPhase.FINAL), RoomTaskFlow.next(s, emptyList(), listOf(marianne, rex), reviewers = listOf(marianne)))
    }

    @Test
    fun `B7 - the cues tell the lead about helpers and a one-to-one chat, and a helper to answer with the facts`() {
        val s = state("e1e00000-0000-0000-0000-000000000000" to read(rex).copy(goal = "three options"), phase = TeamPhase.PLANNING)
        val plain = RoomTaskFlow.planCue(s.copy(helpers = false), "Sam", listOf("Marianne" to "", "Rex" to "looks things up"))
        assertFalse(plain.contains("helper"))
        val crew = RoomTaskFlow.planCue(s, "Sam", listOf("Marianne" to ""), leadTakesActs = true)
        assertTrue(crew, crew.contains("Always set kind"))
        assertTrue(crew, crew.contains("kind=act items are yours"))
        val cue = RoomTaskFlow.helperCue(s, row("e1e00000-0000-0000-0000-000000000000", RoomTaskEntity.Status.OPEN, title = "Find hotels"), "(board)")
        assertTrue(cue, cue.contains("Find hotels") && cue.contains("Goal: three options") && cue.contains("Read only"))
        assertTrue(cue, cue.contains("final reply"))
        assertFalse("a helper has no board tools", cue.contains("room_task"))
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
    fun `the lead's check spends a turn, so a task that only checks runs out`() {
        val s = state("i1" to read(rex), phase = TeamPhase.CHECK)
        val open = listOf(row("i1", RoomTaskEntity.Status.OPEN))
        val checked = RoomTaskFlow.afterCheck(s, open, roster, "keep going", null, false, checked = true)
        assertEquals(1, checked.turnsUsed)
        assertEquals(TeamPhase.RUNNING, checked.phase)
        // The last turn goes on the check itself: the work that would follow has none left.
        val last = RoomTaskFlow.afterCheck(s.copy(turnsUsed = RoomTaskFlow.TURN_CAP - 1), open, roster, "keep going", null, false, checked = true)
        assertEquals(RoomTaskFlow.OUT_OF_TURNS, last.question)
        assertEquals("a replan in the last turn waits for the owner too", RoomTaskFlow.OUT_OF_TURNS,
            RoomTaskFlow.afterCheck(s.copy(turnsUsed = RoomTaskFlow.TURN_CAP - 1), open, roster, "replanned", null, true, checked = true).question)
    }

    @Test
    fun `a second batch of three reads still fits after a batch and its check`() {
        val items = arrayOf(
            "i1" to read(rex), "i2" to read(juno), "i3" to read(marianne),
            "i4" to read(rex), "i5" to read(juno), "i6" to read(marianne),
        )
        val firstDone = listOf("i1", "i2", "i3").map { row(it, RoomTaskEntity.Status.DONE) } +
            listOf("i4", "i5", "i6").map { row(it, RoomTaskEntity.Status.OPEN) }
        val worked = RoomTaskFlow.afterWork(state(*items), firstDone, doneBefore = 0, ran = 3)
        val checked = RoomTaskFlow.afterCheck(worked, firstDone, roster, "keep going", null, false, checked = true)

        assertEquals(4, checked.turnsUsed)
        assertEquals(TeamPhase.RUNNING, checked.phase)
        assertEquals(listOf("i4", "i5", "i6"), RoomTaskFlow.batch(checked, firstDone, roster))
    }

    @Test
    fun `a work step where nothing could start counts a stall and goes to the check`() {
        val s = state("i1" to read(rex))
        val blocked = listOf(row("i1", RoomTaskEntity.Status.BLOCKED))
        val worked = RoomTaskFlow.afterWork(s, blocked, doneBefore = 0, ran = 0)
        assertEquals(TeamPhase.CHECK, worked.phase)
        assertEquals(1, worked.stalls)
        assertEquals(0, worked.turnsUsed)
        // With the item blocked there is nothing to work on: the check asks the owner, naming it.
        val asked = RoomTaskFlow.afterCheck(worked, blocked.map { it.copy(blockedOn = "held by Vera, who is not in this room any more") }, roster, "hmm", null, false, checked = true)
        assertEquals(TeamPhase.ASK_OWNER, asked.phase)
        assertTrue(asked.question!!.contains("held by Vera"))
    }

    @Test
    fun `an item that cannot start is blocked whoever holds it, and a finished one is left alone`() = runBlocking {
        val held = store.add("c", "Find hotels", roundId = "t1")!!
        store.claim(held, "someone-who-left", leaseMs = 45 * 60_000L)
        val finished = store.add("c", "Done already", roundId = "t1")!!
        store.claim(finished, rex.toString())
        store.complete(finished, rex.toString(), "3 found")

        assertTrue(store.blockUnstartable(held, "held by someone who is not in this room any more"))
        assertFalse(store.blockUnstartable(finished, "x"))

        val row = store.find(held)!!
        assertEquals(RoomTaskEntity.Status.BLOCKED.wire, row.status)
        assertNull(row.ownerMember)
        assertEquals("held by someone who is not in this room any more", row.blockedOn)
        assertEquals(RoomTaskEntity.Status.DONE.wire, store.find(finished)!!.status)
        // A delegated run still working on an item is busy, not stuck: its run id must stay for reconcile.
        val delegated = store.add("c", "Read the reviews", roundId = "t1")!!
        store.claimForRun(delegated, "someone-who-left", "run-1")
        assertFalse(store.blockUnstartable(delegated, "x"))
        assertEquals("run-1", store.find(delegated)!!.runId)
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
        // B7: an item without kind is an act item (attended, with approvals), never a background read.
        assertEquals(listOf(TeamItem.KIND_READ, TeamItem.KIND_ACT, TeamItem.KIND_ACT), items.map { it.kind })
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
