package me.rerere.rikkahub.ui.components.subagent

import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentTemplates
import me.rerere.rikkahub.ui.components.subagent.SubAgentRosterOps.NameProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Batch 4 Team - the roster rules behind the drawer's Team section and its sheets: names, saving
 * into the assistant (the first teammate switches sub-agents on), Undo, Teach, the folded rows,
 * the live runs, "Ask directly", and the desk's past runs read from the ledger.
 */
class SubAgentRosterOpsTest {

    private fun teammate(name: String, enabled: Boolean = true) = SubAgentProfile(name = name, enabled = enabled)

    @Test
    fun `a name is needed, has no @, and is unique on this team`() {
        val scout = teammate("Scout")
        val roster = listOf(scout)
        val newcomer = Uuid.random()
        assertEquals(NameProblem.EMPTY, SubAgentRosterOps.checkName("  ", newcomer, roster, emptyList()).problem)
        assertEquals(NameProblem.AT_SIGN, SubAgentRosterOps.checkName("@Scout2", newcomer, roster, emptyList()).problem)
        assertEquals(NameProblem.TAKEN, SubAgentRosterOps.checkName(" scout ", newcomer, roster, emptyList()).problem)
        assertTrue("keeping its own name is fine", SubAgentRosterOps.checkName("Scout", scout.id, roster, emptyList()).ok)
    }

    @Test
    fun `a start point brings its own picture, else keeps the one he uploaded`() {
        assertEquals("file:///own.png", SubAgentRosterOps.startImage("file:///own.png", "file:///upload.png"))
        assertEquals("file:///upload.png", SubAgentRosterOps.startImage(null, "file:///upload.png"))
        assertNull(SubAgentRosterOps.startImage(null, null))
    }

    @Test
    fun `a clash with an assistant only warns`() {
        val check = SubAgentRosterOps.checkName("rex", Uuid.random(), emptyList(), listOf("Rex", "Juno"))
        assertTrue(check.ok)
        assertEquals("Rex", check.clashesWith)
        assertNull(SubAgentRosterOps.checkName("Quant", Uuid.random(), emptyList(), listOf("Rex")).clashesWith)
    }

    @Test
    fun `the first teammate switches sub-agents on, later ones leave his switch alone`() {
        val bare = Assistant(localTools = listOf(LocalToolOption.TimeInfo))
        val one = SubAgentRosterOps.upsert(bare, teammate("Scout"))
        assertTrue(LocalToolOption.SubAgents in one.localTools)
        assertTrue(LocalToolOption.TimeInfo in one.localTools)
        assertEquals(listOf("Scout"), one.subAgents.map { it.name })

        val switchedOff = one.copy(localTools = one.localTools - LocalToolOption.SubAgents)
        val two = SubAgentRosterOps.upsert(switchedOff, teammate("Scribe"))
        assertFalse(LocalToolOption.SubAgents in two.localTools)
        assertEquals(listOf("Scout", "Scribe"), two.subAgents.map { it.name })

        val already = Assistant(localTools = listOf(LocalToolOption.SubAgents))
        assertEquals(1, SubAgentRosterOps.upsert(already, teammate("Scout")).localTools.count { it == LocalToolOption.SubAgents })
    }

    @Test
    fun `editing keeps the teammate in its place`() {
        val a = teammate("A")
        val b = teammate("B")
        val c = teammate("C")
        val edited = SubAgentRosterOps.upsert(Assistant(subAgents = listOf(a, b, c)), b.copy(description = "new"))
        assertEquals(listOf("A", "B", "C"), edited.subAgents.map { it.name })
        assertEquals("new", edited.subAgents[1].description)
        val off = SubAgentRosterOps.edit(edited, c.id) { it.copy(enabled = false) }
        assertFalse(off.subAgents[2].enabled)
        assertEquals(off, SubAgentRosterOps.edit(off, Uuid.random()) { it.copy(enabled = true) })
    }

    @Test
    fun `remove then undo puts it back where it was, once`() {
        val a = teammate("A")
        val b = teammate("B")
        val c = teammate("C")
        val (without, removed) = SubAgentRosterOps.remove(Assistant(subAgents = listOf(a, b, c)), b.id)
        assertEquals(listOf("A", "C"), without.subAgents.map { it.name })
        assertEquals(1, removed!!.index)
        val back = SubAgentRosterOps.restore(without, removed)
        assertEquals(listOf("A", "B", "C"), back.subAgents.map { it.name })
        assertEquals(back, SubAgentRosterOps.restore(back, removed))
        assertNull(SubAgentRosterOps.remove(back, Uuid.random()).second)
    }

    @Test
    fun `teach keeps the last ten one-line lessons, newest last`() {
        var lessons = emptyList<String>()
        (1..12).forEach { lessons = SubAgentRosterOps.teach(lessons, "lesson $it") }
        assertEquals(SubAgentRosterOps.LESSONS_MAX, lessons.size)
        assertEquals("lesson 3", lessons.first())
        assertEquals("lesson 12", lessons.last())

        lessons = SubAgentRosterOps.teach(lessons, "  LESSON 5 ")
        assertEquals(SubAgentRosterOps.LESSONS_MAX, lessons.size)
        assertEquals("LESSON 5", lessons.last())
        assertEquals(1, lessons.count { it.equals("lesson 5", ignoreCase = true) })

        assertEquals(lessons, SubAgentRosterOps.teach(lessons, "   \n "))
        assertEquals(listOf("skip SEO blogs"), SubAgentRosterOps.teach(emptyList(), "skip\nSEO   blogs"))
        assertEquals(SubAgentRosterOps.LESSON_MAX_CHARS, SubAgentRosterOps.teach(emptyList(), "x".repeat(500)).single().length)

        assertEquals(listOf("a", "c"), SubAgentRosterOps.forget(listOf("a", "b", "c"), 1))
        assertEquals(listOf("a"), SubAgentRosterOps.forget(listOf("a"), 5))
    }

    @Test
    fun `rows fold at four in his order, but a working one is never folded away`() {
        val roster = (1..6).map { teammate("T$it") }
        assertEquals(roster.take(4), SubAgentRosterOps.visibleRows(roster, expanded = false, working = emptySet()))
        assertEquals(roster, SubAgentRosterOps.visibleRows(roster, expanded = true, working = emptySet()))
        assertEquals(
            roster.take(4) + roster[5],
            SubAgentRosterOps.visibleRows(roster, expanded = false, working = setOf(roster[5].id, roster[1].id)),
        )
        val small = roster.take(3)
        assertEquals(small, SubAgentRosterOps.visibleRows(small, expanded = false, working = emptySet()))
    }

    @Test
    fun `live runs are that teammate's unfinished ones, newest first`() {
        val scout = teammate("Scout")
        val runs = listOf(
            member("r1", scout.id, MemberState.TOOL, startedAt = 2),
            member("r2", scout.id, MemberState.QUEUED, startedAt = 3),
            member("r3", scout.id, MemberState.DONE, startedAt = 1, endedAt = 5),
            member("r4", scout.id, MemberState.WRITING, startedAt = 6, endedAt = 9),
            member("r5", Uuid.random(), MemberState.THINKING, startedAt = 4),
        ).associateBy { it.runId }
        assertEquals(listOf("r2", "r1"), SubAgentRosterOps.liveRunsOf(runs, scout.id).map { it.runId })
        assertEquals(setOf(scout.id), SubAgentRosterOps.workingIds(runs, listOf(scout, teammate("Idle"))))
    }

    @Test
    fun `ask directly puts the mention in front, once`() {
        assertEquals("@Scout ", SubAgentRosterOps.askDirectlyDraft("", "Scout"))
        assertEquals("@Scout find prices", SubAgentRosterOps.askDirectlyDraft("  find prices", "Scout"))
        assertEquals("@Scout find prices", SubAgentRosterOps.askDirectlyDraft("@Scout find prices", "Scout"))
        assertEquals("@Writer Bot ", SubAgentRosterOps.askDirectlyDraft("", " Writer Bot "))
    }

    @Test
    fun `past runs are the ledger rows stamped with its id, newest first`() {
        val id = Uuid.random()
        val rows = listOf(
            row("a", startedAt = 10, meta = """{"agent_id":"$id","label":"Prices","tokens_in":1000,"tokens_out":200,"child_conversation_id":"c1"}"""),
            row("b", startedAt = 20, meta = """{"agent_id":"$id","label":"Later"}"""),
            row("c", startedAt = 30, meta = """{"agent_id":"${Uuid.random()}"}"""),
            row("d", startedAt = 40, meta = """{"agent_id":"$id"}""", kind = "cron"),
            row("e", startedAt = 50, meta = "{not json"),
            row("f", startedAt = 60, meta = null),
        )
        val runs = SubAgentRosterOps.pastRunsOf(rows, id)
        assertEquals(listOf("b", "a"), runs.map { it.runId })
        assertEquals("Prices", runs[1].label)
        assertEquals(1_200L, runs[1].tokens)
        assertEquals("c1", runs[1].childConversationId)
        assertNull(runs[0].tokens)
        assertNull(runs[0].childConversationId)
    }

    @Test
    fun `saving trims, caps the routing line, and keeps own memory for linked teammates only`() {
        val saved = SubAgentRosterOps.sanitize(
            SubAgentProfile(
                name = "  Scout  ",
                description = "x".repeat(300),
                avatar = " ",
                memory = SubAgentTemplates.MEMORY_OWN,
                lessons = (1..14).map { "l$it" },
            ),
        )
        assertEquals("Scout", saved.name)
        assertEquals(SubAgentTemplates.DESCRIPTION_MAX, saved.description.length)
        assertNull(saved.avatar)
        assertEquals(SubAgentTemplates.MEMORY_NONE, saved.memory)
        assertEquals(SubAgentRosterOps.LESSONS_MAX, saved.lessons.size)
        assertEquals("l14", saved.lessons.last())

        val linked = SubAgentRosterOps.sanitize(SubAgentProfile(name = "Rex", linkedAssistantId = Uuid.random(), memory = SubAgentTemplates.MEMORY_OWN))
        assertEquals(SubAgentTemplates.MEMORY_OWN, linked.memory)
        assertEquals(SubAgentTemplates.MEMORY_NONE, SubAgentRosterOps.sanitize(SubAgentProfile(memory = "everything")).memory)
    }

    @Test
    fun `token counts read short`() {
        assertEquals("0", SubAgentRosterOps.compactTokens(-5))
        assertEquals("950", SubAgentRosterOps.compactTokens(950))
        assertEquals("1.2k", SubAgentRosterOps.compactTokens(1_234))
        assertEquals("10k", SubAgentRosterOps.compactTokens(9_960))
        assertEquals("12k", SubAgentRosterOps.compactTokens(12_345))
        assertEquals("1.5M", SubAgentRosterOps.compactTokens(1_500_000))
    }

    private fun member(runId: String, agentId: Uuid, state: MemberState, startedAt: Long, endedAt: Long? = null) = MemberLive(
        runId = runId,
        agentId = agentId.toString(),
        agentName = "Scout",
        state = state,
        startedAtMs = startedAt,
        endedAtMs = endedAt,
    )

    private fun row(domainId: String, startedAt: Long, meta: String?, kind: String = "subagent") = AgentRun(
        id = "ledger-$domainId",
        kind = kind,
        domainId = domainId,
        status = "succeeded",
        createdAtMs = startedAt,
        updatedAtMs = startedAt,
        startedAtMs = startedAt,
        finishedAtMs = startedAt + 5,
        metadataJson = meta,
    )
}
