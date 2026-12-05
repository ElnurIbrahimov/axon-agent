package me.rerere.rikkahub.subagent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.utf8Length
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: one call, one joined result. Each member's result has a byte share
 * (`min(6 KB, 28 KB / N)`, cut with the in-band marker), and the team's status says whether all,
 * some or none of it worked: a partial failure reads "partial", never "done".
 */
class SubAgentTeamPlanTest {

    private fun run(id: String, status: SubAgentStatus, result: String? = null, error: String? = null) = SubAgentRun(
        id = id,
        parentChatId = "chat",
        parentAssistantId = "asst",
        label = "label-$id",
        task = "task",
        modelId = null,
        tools = null,
        runInBackground = false,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = status,
        result = result,
        error = error,
        startedAtMs = 1_000L,
        finishedAtMs = 43_000L,
        tokensIn = 1_000,
        tokensOut = 234,
        tripCount = 3,
        teamId = "call-1",
        childConversationId = "child-$id",
    )

    @Test
    fun `tasks parse in order, and an unusable list is refused`() {
        val specs = SubAgentTeam.parseTasks(
            Json.parseToJsonElement("""[{"agent":"Scout","task":"papers","label":"Papers"},{"task":" products "}]"""),
        )!!
        assertEquals(listOf("papers", "products"), specs.map { it.task })
        assertEquals("Scout", specs[0].agent)
        assertEquals("Papers", specs[0].label)
        assertNull(specs[1].agent)
        assertNull("not an array", SubAgentTeam.parseTasks(Json.parseToJsonElement("""{"task":"x"}""")))
        assertNull("an entry with no task", SubAgentTeam.parseTasks(Json.parseToJsonElement("""[{"task":"x"},{"agent":"Scout"}]""")))
        assertNull("an entry that is not an object", SubAgentTeam.parseTasks(Json.parseToJsonElement("""["x"]""")))
    }

    @Test
    fun `each member's share is min of 6 KB and 28 KB over N`() {
        assertEquals(6 * 1024, SubAgentTeam.memberResultBytes(1))
        assertEquals(6 * 1024, SubAgentTeam.memberResultBytes(4))
        assertEquals(28 * 1024 / 5, SubAgentTeam.memberResultBytes(5))
        assertEquals(28 * 1024 / 6, SubAgentTeam.memberResultBytes(6))
    }

    @Test
    fun `a long result is cut to its share with the marker, and the whole team fits one tool output`() {
        val runs = (1..6).map { run("r$it", SubAgentStatus.SUCCEEDED, result = "x".repeat(50_000)) }
        val envelope = SubAgentTeam.envelope("call-1", runs, emptyMap(), emptyMap(), waitAny = false, nowMs = 0L)
        val members = envelope["members"]!!.jsonArray
        members.forEach { member ->
            val result = (member.jsonObject["result"] as JsonPrimitive).content
            assertTrue("cut with the in-band marker", result.contains("truncated"))
            assertTrue(utf8Length(result) <= SubAgentTeam.memberResultBytes(6) + 200)
        }
        assertTrue("one team under the 32 KB tool cap", utf8Length(envelope.toString()) < 32 * 1024)
    }

    @Test
    fun `the envelope has the contract's shape`() {
        val envelope = SubAgentTeam.envelope(
            teamId = "call-1",
            runs = listOf(run("a", SubAgentStatus.SUCCEEDED, result = "Found 3 papers.")),
            evidence = mapOf("a" to SubAgentEvidence(listOf("search_web", "web_fetch"), searches = 2, sourcesRead = 4)),
            agentNames = mapOf("a" to "Scout"),
            waitAny = false,
            nowMs = 0L,
        )
        assertEquals("call-1", (envelope["team"] as JsonPrimitive).content)
        assertEquals("done", (envelope["status"] as JsonPrimitive).content)
        assertEquals("full text: subagent_get(id)", (envelope["note"] as JsonPrimitive).content)
        val member = envelope["members"]!!.jsonArray.single().jsonObject
        fun text(key: String) = (member[key] as? JsonPrimitive)?.contentOrNull
        assertEquals("a", text("id"))
        assertEquals("Scout", text("agent"))
        assertEquals("SUCCEEDED", text("status"))
        assertEquals("Found 3 papers.", text("result"))
        assertNull(text("error"))
        assertEquals("3", text("steps"))
        assertEquals(listOf("search_web", "web_fetch"), (member["tools_used"] as JsonArray).map { (it as JsonPrimitive).content })
        assertEquals("2", text("searches"))
        assertEquals("4", text("sources_read"))
        assertEquals("1234", text("tokens"))
        assertEquals("42", text("seconds"))
        assertEquals("child-a", text("child_conversation_id"))
        assertTrue("an ad-hoc member's agent is null", envelope.let {
            val adHoc = SubAgentTeam.envelope("t", listOf(run("b", SubAgentStatus.SUCCEEDED)), emptyMap(), emptyMap(), false, 0L)
            (adHoc["members"]!!.jsonArray.single().jsonObject["agent"] as JsonPrimitive).contentOrNull == null
        })
    }

    @Test
    fun `a partial failure gives a partial envelope`() {
        val runs = listOf(
            run("a", SubAgentStatus.SUCCEEDED, result = "ok"),
            run("b", SubAgentStatus.FAILED, error = "model error"),
            run("c", SubAgentStatus.TIMED_OUT, error = "exceeded 300-second cap"),
        )
        val envelope = SubAgentTeam.envelope("call-1", runs, emptyMap(), emptyMap(), waitAny = false, nowMs = 0L)
        assertEquals("partial", (envelope["status"] as JsonPrimitive).content)
        val failed = envelope["members"]!!.jsonArray[1].jsonObject
        assertEquals("model error", (failed["error"] as JsonPrimitive).content)
    }

    @Test
    fun `team status covers done, failed, running and wait any`() {
        assertEquals("done", SubAgentTeam.teamStatus(listOf(SubAgentStatus.SUCCEEDED, SubAgentStatus.SUCCEEDED), waitAny = false))
        assertEquals("failed", SubAgentTeam.teamStatus(listOf(SubAgentStatus.FAILED, SubAgentStatus.CANCELLED), waitAny = false))
        assertEquals("running", SubAgentTeam.teamStatus(listOf(SubAgentStatus.SUCCEEDED, SubAgentStatus.RUNNING), waitAny = false))
        assertEquals("running", SubAgentTeam.teamStatus(listOf(SubAgentStatus.PENDING, SubAgentStatus.PENDING), waitAny = false))
        assertEquals(
            "with wait any, one good answer is the answer; the stopped ones were stopped on purpose",
            "done",
            SubAgentTeam.teamStatus(listOf(SubAgentStatus.SUCCEEDED, SubAgentStatus.CANCELLED), waitAny = true),
        )
    }

    @Test
    fun `a suppressed result stays out of the envelope`() {
        val quiet = run("a", SubAgentStatus.SUCCEEDED, result = "secret").copy(noResult = true)
        val member = SubAgentTeam.envelope("t", listOf(quiet), emptyMap(), emptyMap(), false, 0L)["members"]!!.jsonArray.single() as JsonObject
        assertNull((member["result"] as JsonPrimitive).contentOrNull)
    }

    @Test
    fun `a foreground team stops waiting before the tool envelope ends`() {
        // The join waited with no bound, so the 15-minute tool envelope cancelled the call and
        // every member's finished result was lost with it.
        val envelope = me.rerere.rikkahub.data.ai.TOOL_ENVELOPE_OVERRIDE_MS.getValue("subagent_dispatch")
        assertTrue(TEAM_FOREGROUND_WAIT_MS < envelope)
        assertEquals("a minute left to stop the rest and answer", envelope - 60_000L, TEAM_FOREGROUND_WAIT_MS)
    }

    @Test
    fun `a team waits until a minute before its own call's envelope ends`() {
        // With a turn budget above 15 minutes the envelope is longer, and a fixed 14 minutes cut
        // a team short that still had time.
        val now = 1_000_000L
        assertEquals(29 * 60_000L, teamForegroundWaitMs(envelopeEndsAtElapsedMs = now + 30 * 60_000L, nowMs = now))
        assertEquals("no time left: answer at once", 0L, teamForegroundWaitMs(envelopeEndsAtElapsedMs = now + 30_000L, nowMs = now))
        assertEquals("unknown envelope: the default", TEAM_FOREGROUND_WAIT_MS, teamForegroundWaitMs(envelopeEndsAtElapsedMs = null, nowMs = now))
    }
}
