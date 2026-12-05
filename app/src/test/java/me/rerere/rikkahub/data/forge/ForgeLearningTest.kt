package me.rerere.rikkahub.data.forge

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.skills.SkillTestRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ForgeLearningTest {

    private fun tool(name: String, output: String = """{"ok":true}""", input: String = "{}") =
        UIMessagePart.Tool(toolCallId = Uuid.random().toString(), toolName = name, input = input, output = listOf(UIMessagePart.Text(output)))

    private fun assistant(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    private fun conversation(vararg nodes: MessageNode) = Conversation.ofId(id = Uuid.random(), messages = nodes.toList())

    private fun turn(request: String, vararg tools: String, failed: Boolean = false, corrected: Boolean = false, skills: List<String> = emptyList()) =
        TurnView("c", request, tools.toList(), tools.size, failed, corrected, skills)

    @Test
    fun `a conversation splits into turns with their tools, failures and corrections`() {
        val conv = conversation(
            MessageNode.of(UIMessage.user("find flights to Baku and add the cheapest to my calendar")),
            MessageNode.of(assistant(tool("search_web"), tool("use_skill", input = """{"name":"travel"}"""), tool("calendar_add"), UIMessagePart.Text("done"))),
            MessageNode.of(UIMessage.user("no, the morning one")),
            MessageNode(
                messages = listOf(assistant(UIMessagePart.Text("first")), assistant(UIMessagePart.Text("second"))),
                selectIndex = 1,
            ),
        )
        val turns = turnsOf(conv)
        assertEquals(2, turns.size)
        val first = turns[0]
        assertEquals(listOf("search_web", "calendar_add"), first.tools)
        assertEquals(listOf("travel"), first.skillsUsed)
        assertTrue("the next message corrected it", first.corrected)
        assertFalse(first.failed)
        assertTrue("an answer with two versions was regenerated", turns[1].corrected)
    }

    @Test
    fun `a tool error or a blocked call fails the turn`() {
        val errored = conversation(
            MessageNode.of(UIMessage.user("check the weather")),
            MessageNode.of(assistant(tool("get_weather", output = """{"error":"timeout"}"""))),
        )
        assertTrue(turnsOf(errored).single().failed)
        val blocked = conversation(
            MessageNode.of(UIMessage.user("send it")),
            MessageNode.of(assistant(tool("send_sms").copy(approvalState = ToolApprovalState.Denied("no")))),
        )
        assertTrue(turnsOf(blocked).single().failed)
    }

    @Test
    fun `a procedure repeated successfully three times is a candidate`() {
        val turns = listOf(
            turn("summarize the arxiv paper on attention", "search_web", "web_extract"),
            turn("summarize this arxiv paper about diffusion", "search_web", "web_extract"),
            turn("summarize the new arxiv paper on agents", "search_web", "web_extract", "search_web"),
            turn("summarize arxiv paper", "search_web", "web_extract", failed = true),
            turn("what's the weather", "get_weather", "search_web"),
        )
        val candidates = mineTrajectories(turns)
        assertEquals(1, candidates.size)
        val candidate = candidates.single()
        assertEquals(listOf("search_web", "web_extract"), candidate.signature)
        assertEquals("the failed turn does not count", 3, candidate.count)
        assertEquals(7, candidate.stepsSaved)
    }

    @Test
    fun `unrelated requests on the same tools do not cluster, and skill-driven turns are left out`() {
        val turns = listOf(
            turn("summarize the arxiv paper on attention", "search_web", "web_extract"),
            turn("book a table at a sushi place", "search_web", "web_extract"),
            turn("convert this recipe to metric units", "search_web", "web_extract"),
            turn("summarize arxiv paper on agents", "search_web", "web_extract", skills = listOf("papers")),
        )
        assertTrue(mineTrajectories(turns).isEmpty())
        assertTrue("single-tool turns are not procedures", mineTrajectories(List(4) { turn("weather today", "get_weather") }).isEmpty())
    }

    @Test
    fun `skill usage counts failed and corrected uses against the skill`() {
        val usage = skillUsage(
            listOf(
                turn("a", "x", skills = listOf("papers")),
                turn("b", "x", corrected = true, skills = listOf("papers")),
                turn("c", "x", failed = true, skills = listOf("papers")),
                turn("d", "x"),
            )
        ).getValue("papers")
        assertEquals(3, usage.uses)
        assertEquals(1, usage.successes)
        assertEquals(2, usage.failures.size)
        assertTrue(usage.successRate < ForgeEngine.IMPROVE_BELOW)
    }

    @Test
    fun `corrections are recognised from how the next message starts`() {
        assertTrue(isCorrection("No, that's the wrong file"))
        assertTrue(isCorrection("that's not what I asked"))
        assertTrue(isCorrection("Try again with the other account"))
        assertFalse(isCorrection("thanks, now do the same for March"))
        assertFalse(isCorrection(null))
    }

    @Test
    fun `undeclared tools are out of scope, meta tools and an empty declaration are not`() {
        assertEquals(listOf("send_sms"), outOfScopeTools(listOf("search_web", "use_skill", "send_sms", "send_sms"), listOf("search_web")))
        assertTrue(outOfScopeTools(listOf("anything"), emptyList()).isEmpty())
    }

    @Test
    fun `the judge's score is read from its JSON and clamped`() {
        assertEquals(8.0 to "good", parseJudge("""Sure: {"score": 8, "reason": "good"}"""))
        assertEquals(10.0, parseJudge("""{"score": 14, "reason": "x"}""")!!.first, 0.0)
        assertNull(parseJudge("no json here"))
    }

    @Test
    fun `a patch must strictly beat the current version`() {
        fun card(vararg scores: Double) = Scorecard(scores.map { CaseResult("i", "r", it, it >= PASS_SCORE, "") })
        assertTrue(card(8.0, 8.0, 3.0).beats(card(8.0, 2.0, 3.0)))
        assertFalse("the same passes and a near-equal mean is not better", card(8.0, 4.0).beats(card(8.0, 3.8)))
        assertTrue(card(8.0, 6.5).beats(card(8.0, 4.0)))
        assertEquals("2/3", card(8.0, 9.0, 1.0).label)
    }

    private class FakeDriver(private val answer: String, private val tools: List<String>) : SkillTestRunner.Driver {
        override suspend fun currentAssistantId(): Uuid = Uuid.random()
        override suspend fun startConversation(conv: Conversation) = Unit
        override fun send(conv: Conversation, parts: List<UIMessagePart>) = Unit
        override suspend fun awaitGenerationDone(conversationId: Uuid, timeoutMs: Long) = true
        override suspend fun harvest(conversationId: Uuid) = SkillTestRunner.HarvestResult(answer, emptyList(), tools)
        override suspend fun cleanup(conv: Conversation) = Unit
    }

    @Test
    fun `the evaluator grades each case and fails one that used an undeclared tool`() = runBlocking {
        val evaluator = SkillEvaluator(
            runnerFor = { body -> SkillTestRunner(FakeDriver("the summary", listOf("search_web", "send_sms")), { body }) },
            judge = { """{"score": 9, "reason": "covers it"}""" },
        )
        val card = evaluator.evaluate(
            skillName = "papers",
            body = "steps",
            allowedTools = listOf("search_web"),
            cases = listOf(SkillTestCase("summarize x", "has 3 bullets"), SkillTestCase("summarize y", "cites the link")),
        )
        assertEquals(2, card.total)
        assertEquals(0, card.passed)
        assertEquals(listOf("send_sms"), card.cases.first().outOfScope)
        assertEquals(9.0, card.meanScore, 0.0)

        val inScope = SkillEvaluator(
            runnerFor = { body -> SkillTestRunner(FakeDriver("the summary", listOf("search_web")), { body }) },
            judge = { """{"score": 9, "reason": "covers it"}""" },
        ).evaluate("papers", "steps", listOf("search_web"), listOf(SkillTestCase("summarize x", "has 3 bullets")))
        assertEquals("1/1", inScope.label)
    }

    @Test
    fun `a trajectory draft needs a valid suite and tool names`() {
        val ok = """{"name":"arxiv-digest","title":"arXiv digest","description":"Summarize an arXiv paper","body":"1. search_web\n2. web_extract","rationale":"seen 3x","allowed_tools":["search_web","web_extract"],"tests":[{"input":"summarize 2501.1","rubric":"3 bullets"},{"input":"summarize attention paper","rubric":"cites link"}]}"""
        val draft = parseTrajectoryDraft(ok, emptySet()).getOrThrow()
        assertEquals(listOf("search_web", "web_extract"), draft.allowedTools)
        assertEquals(2, draft.tests.size)
        val file = forgeSkillFile(draft)
        assertTrue(file, file.contains("allowed_tools: search_web, web_extract") && file.contains("version: 1"))
        assertEquals(listOf("search_web", "web_extract"), allowedToolsOf(file))

        val oneCase = ok.replace(""",{"input":"summarize attention paper","rubric":"cites link"}""", "")
        assertTrue(parseTrajectoryDraft(oneCase, emptySet()).isFailure)
        assertTrue(parseTrajectoryDraft("{}", emptySet()).isFailure)
    }

    @Test
    fun `an improvement keeps the suite, adds the failed cases and bumps the version`() {
        val current = ForgeDraft("arxiv-digest", "t", "d", "old body", "", emptyList(), listOf("search_web"),
            listOf(SkillTestCase("a", "r1"), SkillTestCase("b", "r2")), version = 2)
        val patched = parseImprovement(
            """{"body":"new body","rationale":"handles PDFs","tests":[{"input":"c","rubric":"r3"},{"input":"a","rubric":"dup"}]}""",
            current,
        ).getOrThrow()
        assertEquals("new body", patched.body)
        assertEquals(3, patched.version)
        assertEquals(listOf("a", "b", "c"), patched.tests.map { it.input })
        assertEquals(listOf("search_web"), patched.allowedTools)
    }

    @Test
    fun `suites and scorecards survive their files`() {
        val cases = listOf(SkillTestCase("in", "rubric"))
        assertEquals(cases, decodeTests(encodeTests(cases)))
        assertTrue(decodeTests("not json").isEmpty())
        val card = Scorecard(listOf(CaseResult("in", "rubric", 8.0, true, "ok", listOf("x"))), 5L)
        assertEquals(card, decodeScorecard(encodeScorecard(card)))
    }
}
