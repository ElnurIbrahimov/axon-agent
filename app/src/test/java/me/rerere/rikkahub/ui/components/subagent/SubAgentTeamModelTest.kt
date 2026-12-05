package me.rerere.rikkahub.ui.components.subagent

import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.ai.cost.CostEstimate
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The in-chat team card's rules: briefs, envelope, live merge, counts, labels and evidence. */
class SubAgentTeamModelTest {

    private fun args(json: String) = Json.parseToJsonElement(json)

    private fun output(json: String) = listOf(UIMessagePart.Text(json))

    private fun live(
        runId: String,
        name: String,
        state: MemberState,
        startedAtMs: Long = 1_000L,
        endedAtMs: Long? = null,
        callId: String? = "call-1",
        parent: String? = "parent-chat",
        child: String? = null,
        cost: Double? = null,
        tokens: Long = 0,
        searches: Int = 0,
        read: Int = 0,
        activity: String? = null,
    ) = MemberLive(
        runId = runId,
        parentToolCallId = callId,
        parentConversationId = parent,
        childConversationId = child,
        agentName = name,
        state = state,
        activity = activity,
        tokens = tokens,
        costUsd = cost,
        searches = searches,
        sourcesRead = read,
        startedAtMs = startedAtMs,
        endedAtMs = endedAtMs,
    )

    private fun run(
        id: String,
        label: String,
        status: SubAgentStatus,
        result: String? = null,
        callId: String? = "call-1",
        child: String? = null,
    ) = SubAgentRun(
        id = id,
        parentChatId = "parent-chat",
        parentAssistantId = "assistant-1",
        label = label,
        task = "task of $label",
        modelId = null,
        tools = null,
        runInBackground = false,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = status,
        result = result,
        startedAtMs = 2_000L,
        finishedAtMs = if (status == SubAgentStatus.RUNNING) null else 9_000L,
        tokensIn = 100,
        tokensOut = 50,
        parentToolCallId = callId,
        childConversationId = child,
    )

    // ---- briefs ----

    @Test
    fun `briefs come from tasks, or from the single task of a lone dispatch`() {
        val team = teamBriefsOf(
            args("""{"tasks":[{"agent":"Scout","task":"Find papers","label":"papers"},{"agent":"Skeptic","task":"Check them"},{"task":" "}]}"""),
        )
        assertEquals(listOf(TeamBrief("Scout", "Find papers", "papers"), TeamBrief("Skeptic", "Check them", null)), team)
        assertEquals(listOf(TeamBrief(null, "Look it up", "lookup")), teamBriefsOf(args("""{"task":"Look it up","label":"lookup"}""")))
        assertEquals(emptyList<TeamBrief>(), teamBriefsOf(args("""{"label":"no task"}""")))
        assertEquals(emptyList<TeamBrief>(), teamBriefsOf(null))
    }

    // ---- envelope ----

    @Test
    fun `a team envelope reads every member`() {
        val envelope = parseTeamEnvelope(
            output(
                """{"team":"call-1","status":"partial","members":[
                  {"id":"r1","agent":"Scout","status":"SUCCEEDED","result":"Found two.","steps":4,"tools_used":["search_web","web_fetch"],"searches":2,"sources_read":3,"tokens":1800,"seconds":42,"child_conversation_id":"c1"},
                  {"id":"r2","agent":"Skeptic","status":"failed","error":"timeout","seconds":12.6}
                ],"note":"full text: subagent_get(id)","effect":"dispatched"}""",
            ),
        )!!
        assertEquals("call-1", envelope.teamId)
        assertEquals(2, envelope.members.size)
        val scout = envelope.members[0]
        assertEquals("r1", scout.id)
        assertEquals(listOf("search_web", "web_fetch"), scout.toolsUsed)
        assertEquals(3, scout.sourcesRead)
        assertEquals(1800L, scout.tokens)
        assertEquals("c1", scout.childConversationId)
        assertEquals(12L, envelope.members[1].seconds)
    }

    @Test
    fun `an older single run envelope is one member, and a refusal is the team's error`() {
        val lone = parseTeamEnvelope(
            output("""{"id":"r9","status":"SUCCEEDED","label":"lookup","result":"Done.","tokens_in":10,"tokens_out":5,"trip_count":3,"started_at_ms":1000,"finished_at_ms":31000}"""),
        )!!
        val member = lone.members.single()
        assertEquals("r9", member.id)
        assertEquals("lookup", member.label)
        assertEquals(15L, member.tokens)
        assertEquals(3, member.steps)
        assertEquals(30L, member.seconds)

        val refused = parseTeamEnvelope(output("""{"error":"daily_budget_exceeded","detail":"used up"}"""))!!
        assertEquals("used up", refused.error)
        assertTrue(refused.members.isEmpty())

        assertEquals("boom", parseTeamEnvelope(output("boom"))!!.error)
        assertNull(parseTeamEnvelope(emptyList()))
        assertNull(parseTeamEnvelope(output("""{"something":"else"}""")))
    }

    @Test
    fun `status words map to lane states`() {
        assertEquals(MemberState.DONE, memberStateOfStatus("SUCCEEDED"))
        assertEquals(MemberState.FAILED, memberStateOfStatus("timed_out"))
        assertEquals(MemberState.FAILED, memberStateOfStatus("process_lost"))
        assertEquals(MemberState.STOPPED, memberStateOfStatus("CANCELLED"))
        assertEquals(MemberState.QUEUED, memberStateOfStatus("pending"))
        assertEquals(MemberState.NEEDS_YOU, memberStateOfStatus("awaiting_approval"))
        assertEquals(MemberState.THINKING, memberStateOfStatus("running"))
        assertEquals(MemberState.QUEUED, memberStateOfStatus(null))
    }

    // ---- lanes ----

    @Test
    fun `a team at work follows its briefs, live members matched by name, the rest queued`() {
        val briefs = listOf(TeamBrief("Scout", "a", "papers"), TeamBrief("Skeptic", "b", null), TeamBrief("Quant", "c", null))
        val view = buildTeamView(
            briefs = briefs,
            envelope = null,
            // Skeptic started first, but the lanes keep the brief order.
            live = listOf(
                live("r2", "Skeptic", MemberState.TOOL, startedAtMs = 500L, activity = "Searching the web"),
                live("r1", "Scout", MemberState.WRITING, startedAtMs = 900L),
            ),
            runs = emptyList(),
        )
        assertEquals(listOf("Scout", "Skeptic", "Quant"), view.lanes.map { it.name })
        assertEquals(listOf("lane-0", "lane-1", "lane-2"), view.lanes.map { it.key })
        assertEquals("papers", view.lanes[0].label)
        assertEquals("Searching the web", view.lanes[1].activity)
        assertEquals(MemberState.QUEUED, view.lanes[2].state)
        assertNull(view.lanes[2].runId)
        assertTrue(view.running)
        val counts = view.counts()
        assertEquals(2, counts.working)
        assertEquals(1, counts.queued)
    }

    @Test
    fun `an ended call with nothing running reads as stopped, and a refused team as failed`() {
        val briefs = listOf(TeamBrief("Scout", "a", null))
        val stopped = buildTeamView(briefs, null, emptyList(), emptyList(), interrupted = true)
        assertEquals(MemberState.STOPPED, stopped.lanes.single().state)
        assertFalse(stopped.running)

        val refused = buildTeamView(briefs, TeamEnvelope(error = "cap reached"), emptyList(), emptyList())
        assertEquals(MemberState.FAILED, refused.lanes.single().state)
        assertEquals("cap reached", refused.error)
    }

    @Test
    fun `with an envelope the lanes follow its members and a terminal state beats a working one`() {
        val envelope = TeamEnvelope(
            teamId = "call-1",
            status = "running",
            members = listOf(EnvelopeMember(id = "r1", agent = "Scout", status = "running"), EnvelopeMember(id = "r2", agent = "Skeptic", status = "running")),
        )
        val view = buildTeamView(
            briefs = listOf(TeamBrief("Scout", "find", "papers"), TeamBrief("Skeptic", "check", null)),
            envelope = envelope,
            // The live entry still says writing, the registry already has the end.
            live = listOf(live("r1", "Scout", MemberState.WRITING, child = "c1", tokens = 900)),
            runs = listOf(run("r1", "Scout", SubAgentStatus.SUCCEEDED, result = "Found two papers.")),
        )
        assertEquals(listOf("r1", "r2"), view.lanes.map { it.runId })
        val scout = view.lanes[0]
        assertEquals(MemberState.DONE, scout.state)
        assertNull("a finished lane says no live activity", scout.activity)
        assertEquals("Found two papers.", scout.result)
        assertEquals("c1", scout.childConversationId)
        assertEquals(900L, scout.tokens)
        assertEquals("find", scout.brief)
        assertEquals(MemberState.THINKING, view.lanes[1].state)
        assertEquals(1, view.counts().done)
    }

    @Test
    fun `a run nobody briefed still gets a lane`() {
        val view = buildTeamView(emptyList(), null, listOf(live("r7", "Ad hoc", MemberState.THINKING)), emptyList())
        assertEquals("r7", view.lanes.single().key)
        assertEquals("Ad hoc", view.lanes.single().name)
    }

    @Test
    fun `the ledger settles a lane memory lost`() {
        val view = TeamView(lanes = listOf(TeamLane(key = "lane-0", runId = "r1", state = MemberState.THINKING)))
        assertEquals(listOf("r1"), lanesToLookUp(view, known = emptySet()))
        assertEquals(emptyList<String>(), lanesToLookUp(view, known = setOf("r1")))
        val row = AgentRun(
            id = "row", kind = "subagent", domainId = "r1", parentRunId = "parent-chat", status = "process_lost",
            createdAtMs = 1L, updatedAtMs = 2L, startedAtMs = 1_000L, finishedAtMs = 5_000L, lastError = "lost",
        )
        val settled = applyLedger(view, mapOf("r1" to row)) { "child-1" }.lanes.single()
        assertEquals(MemberState.FAILED, settled.state)
        assertEquals("lost", settled.error)
        assertEquals("child-1", settled.childConversationId)
        // A row still running changes nothing.
        val stillRunning = applyLedger(view, mapOf("r1" to row.copy(status = "running"))).lanes.single()
        assertEquals(MemberState.THINKING, stillRunning.state)
    }

    @Test
    fun `the call's members are picked by call id or by the ids its envelope names`() {
        val members = mapOf(
            "a" to live("a", "A", MemberState.THINKING, callId = "call-1", startedAtMs = 2),
            "b" to live("b", "B", MemberState.THINKING, callId = "call-2"),
            "c" to live("c", "C", MemberState.THINKING, callId = null, startedAtMs = 1),
        )
        assertEquals(listOf("c", "a"), liveOfCall(members, "call-1", setOf("c")).map { it.runId })
        assertEquals(listOf("c"), liveOfCall(members, "", setOf("c")).map { it.runId })
        val runs = mapOf("x" to run("x", "X", SubAgentStatus.RUNNING, callId = "call-1"), "y" to run("y", "Y", SubAgentStatus.RUNNING, callId = null))
        assertEquals(listOf("x"), runsOfCall(runs, "call-1", emptySet()).map { it.id })
    }

    // ---- header, footer, time ----

    @Test
    fun `time runs to now while working and to the last end once done`() {
        val running = TeamLane(key = "a", state = MemberState.THINKING, startedAtMs = 10_000L)
        assertEquals(42L, laneSeconds(running, nowMs = 52_000L))
        val done = TeamLane(key = "b", state = MemberState.DONE, startedAtMs = 10_000L, endedAtMs = 82_000L)
        assertEquals(72L, laneSeconds(done, nowMs = 999_000L))
        assertEquals(30L, laneSeconds(TeamLane(key = "c", state = MemberState.DONE, seconds = 30), nowMs = 0L))
        assertEquals(42L, teamSeconds(TeamView(lanes = listOf(running, done)), nowMs = 52_000L))
        assertEquals(72L, teamSeconds(TeamView(lanes = listOf(done, done.copy(key = "d", endedAtMs = 40_000L))), nowMs = 0L))
        assertEquals(30L, teamSeconds(TeamView(lanes = listOf(TeamLane(key = "e", state = MemberState.DONE, seconds = 30))), nowMs = 0L))
    }

    @Test
    fun `tokens and cost add up, cost only when known`() {
        val view = TeamView(
            lanes = listOf(
                TeamLane(key = "a", tokens = 12_000, costUsd = 0.003),
                TeamLane(key = "b", tokens = 6_000, costUsd = 0.001),
                TeamLane(key = "c", tokens = 0),
            ),
        )
        assertEquals(18_000L, view.tokens())
        assertEquals(0.004, view.costUsd()!!, 1e-9)
        assertNull(TeamView(lanes = listOf(TeamLane(key = "a"))).costUsd())
    }

    @Test
    fun `labels read the way the card shows them`() {
        assertEquals("0:42", clockLabel(42))
        assertEquals("12:05", clockLabel(725))
        assertEquals("1:02:03", clockLabel(3_723))
        assertEquals("12s", durationLabel(12))
        assertEquals("1m 12s", durationLabel(72))
        assertEquals("1h 2m", durationLabel(3_720))
        assertEquals("950", compactTokens(950))
        assertEquals("1.2k", compactTokens(1_200))
        assertEquals("3k", compactTokens(3_000))
        assertEquals("18k", compactTokens(18_400))
        assertEquals("1.2M", compactTokens(1_230_000))
        assertEquals("$0.004", teamCostLabel(0.004))
        assertEquals("$0.06", teamCostLabel(0.06))
        assertEquals("$0.10", teamCostLabel(0.0996))
        assertEquals("$1.25", teamCostLabel(1.25))
        assertEquals("<$0.001", teamCostLabel(0.0004))
    }

    @Test
    fun `a report collapses to its first sentence as plain words`() {
        assertEquals("Two research lines do planned forgetting.", firstSentence("## Summary\n\nTwo research lines do **planned** forgetting. One product archives."))
        assertEquals("It found e.g. three papers on it.", firstSentence("- It found e.g. three papers on it. Then more."))
        assertEquals("Short.", firstSentence("Short."))
        assertEquals("", firstSentence("   \n  "))
        val long = firstSentence("word ".repeat(80), maxChars = 40)
        assertTrue(long.endsWith("…"))
        assertTrue(long.length <= 40)
    }

    @Test
    fun `the live tail keeps the newest words from a word start`() {
        assertEquals("reading the second paper", liveTailText("reading   the\nsecond **paper**"))
        val tail = liveTailText("alpha beta gamma delta epsilon zeta", maxChars = 20)
        assertTrue(tail.startsWith("…"))
        assertTrue(tail.endsWith("zeta"))
        assertFalse("it starts on a word", tail.drop(1).startsWith(" "))
    }

    // ---- evidence ----

    @Test
    fun `evidence counts what it read and warns when it read nothing`() {
        val done = TeamLane(key = "a", state = MemberState.DONE)
        assertEquals(Evidence.Counts(2, 4), evidenceOf(done.copy(searches = 2, sourcesRead = 4)))
        assertEquals(Evidence.Counts(0, 3), evidenceOf(done.copy(sourcesRead = 3)))
        assertEquals(Evidence.Unread(2), evidenceOf(done.copy(searches = 2)))
        assertEquals(Evidence.NoSources, evidenceOf(done.copy(result = "See https://example.com/paper")))
        assertNull("a writer that needed no sources gets no chip", evidenceOf(done.copy(result = "A short poem.")))
        assertNull("only finished lanes", evidenceOf(done.copy(state = MemberState.WRITING, searches = 2)))
    }

    // ---- faces ----

    @Test
    fun `a member's face is its roster entry by id, then by name, the assistant's own first`() {
        val own = SubAgentProfile(name = "Scout", avatar = "🔭", accent = "teal")
        val shared = SubAgentProfile(name = "scout", accent = "plum")
        val other = SubAgentProfile(name = "Quant")
        assertEquals(own, profileFor(null, " SCOUT ", listOf(own), listOf(shared)))
        assertEquals(other, profileFor(other.id.toString(), "Scout", listOf(own), listOf(other)))
        assertEquals(shared, profileFor(null, "scout", emptyList(), listOf(shared)))
        assertNull(profileFor(null, "", listOf(own), emptyList()))
        assertEquals(Kiln.TEAL, kilnFor(own, "Scout"))
        assertEquals("the same name keeps its colour", kilnFor(null, "Ad hoc"), kilnFor(null, "Ad hoc"))
        val noAccent = SubAgentProfile(id = Uuid.random(), name = "Writer")
        assertEquals(me.rerere.rikkahub.ui.theme.AgentColors.autoKiln(noAccent.id), kilnFor(noAccent, "Writer"))
    }

    @Test
    fun `ring follows the state`() {
        assertEquals(me.rerere.rikkahub.ui.components.room.RingPresence.WORKING, ringOf(MemberState.TOOL))
        assertEquals(me.rerere.rikkahub.ui.components.room.RingPresence.QUEUED, ringOf(MemberState.QUEUED))
        assertEquals(me.rerere.rikkahub.ui.components.room.RingPresence.DONE, ringOf(MemberState.DONE))
        assertEquals(me.rerere.rikkahub.ui.components.room.RingPresence.NEEDS_YOU, ringOf(MemberState.NEEDS_YOU))
    }

    // ---- lanes coming and going ----

    @Test
    fun `a lane that leaves keeps its place while it folds away`() {
        assertEquals(listOf("a", "b", "c"), mergeLaneOrder(listOf("a", "b", "c"), listOf("a", "c")))
        assertEquals(listOf("a", "b"), mergeLaneOrder(listOf("a", "b"), listOf("b")))
        assertEquals(listOf("a", "b", "c", "d"), mergeLaneOrder(listOf("a", "b", "c"), listOf("a", "c", "d")))
        assertEquals(listOf("x"), mergeLaneOrder(emptyList(), listOf("x")))
    }

    // ---- the join message ----

    @Test
    fun `a join message's parts become finished lanes`() {
        val lanes = resultLanes(
            results = listOf(
                UIMessagePart.SubAgentResult("r1", "Scout", "SUCCEEDED", result = "Found it."),
                UIMessagePart.SubAgentResult("r2", "Skeptic", "TIMED_OUT", error = "exceeded 300-second cap"),
            ),
            live = mapOf("r1" to live("r1", "Scout", MemberState.DONE, child = "c1", searches = 1, read = 2)),
            runs = emptyMap(),
        )
        assertEquals(MemberState.DONE, lanes[0].state)
        assertEquals("c1", lanes[0].childConversationId)
        assertEquals(2, lanes[0].sourcesRead)
        assertEquals(MemberState.FAILED, lanes[1].state)
        assertEquals("exceeded 300-second cap", lanes[1].error)
        assertTrue(lanes.none { it.state.working })
    }

    // ---- the parent chat's cost ----

    @Test
    fun `the parent chat's cost includes its sub-agents`() {
        assertEquals(CostEstimate(0.03, false), plusChildCost(CostEstimate(0.01, false), CostEstimate(0.02, false))!!.let { CostEstimate(Math.round(it.usd * 1000) / 1000.0, it.estimated) })
        assertEquals(CostEstimate(0.02, true), plusChildCost(null, CostEstimate(0.02, true)))
        assertEquals(CostEstimate(0.01, false), plusChildCost(CostEstimate(0.01, false), null))
        assertTrue(plusChildCost(CostEstimate(0.01, false), CostEstimate(0.002, true))!!.estimated)
        assertNull(sumCosts(listOf(null, null)))
        assertEquals(0.5, sumCosts(listOf(CostEstimate(0.2, false), null, CostEstimate(0.3, false)))!!.usd, 1e-9)

        val members = listOf(
            live("a", "A", MemberState.TOOL, cost = 0.002),
            live("b", "B", MemberState.DONE, endedAtMs = 5L, cost = 0.5),
            live("c", "C", MemberState.WRITING, parent = "other-chat", cost = 9.0),
        )
        val running = liveChildCost(members, "parent-chat")
        assertEquals(setOf("a"), running.runningIds)
        assertEquals(0.002, running.runningUsd, 1e-9)
    }
}
