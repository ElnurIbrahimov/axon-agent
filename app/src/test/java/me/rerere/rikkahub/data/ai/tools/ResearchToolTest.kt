package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.FakeAgentRunDao
import me.rerere.rikkahub.data.ai.research.DeepResearchEngine
import me.rerere.rikkahub.data.ai.research.ResearchRequest
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.FakeResearchRunDao
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResearchToolTest {

    private val settings = Settings()

    private fun engine(
        complete: suspend (Settings, String, Boolean, Int) -> String?,
        search: suspend (Settings, String, String?) -> List<ResearchSource> = { _, _, _ -> emptyList() },
        read: suspend (ResearchSource) -> ResearchSource = { it },
        totalBudgetMs: Long = DeepResearchEngine.DEFAULT_TOTAL_BUDGET_MS,
    ) = DeepResearchEngine(complete, search, read, totalBudgetMs)

    private fun happyEngine() = engine(
        complete = { _, prompt, _, _ ->
            when {
                prompt.contains("planning") -> """["q1"]"""
                prompt.contains("cited research report") -> "REPORT [citation,a.com](ab12cd)"
                else -> "NONE"
            }
        },
        search = { _, _, _ -> listOf(ResearchSource("ab12cd", "A", "https://a.com/1", "a.com")) },
        read = { it.copy(text = "body") },
    )

    private fun buildTool(
        engine: DeepResearchEngine,
        dao: FakeResearchRunDao,
        ledgerDao: FakeAgentRunDao = FakeAgentRunDao(),
    ): Tool = deepResearchTool(
        engine = engine,
        dao = dao,
        runRepository = AgentRunRepository(ledgerDao),
        settings = settings,
        invocationContext = ToolInvocationContext(callerConversationId = "conv-1"),
    )

    private fun invoke(tool: Tool, args: String) = runBlocking {
        Json.parseToJsonElement(
            (tool.execute(Json.parseToJsonElement(args)) as List<*>)
                .filterIsInstance<UIMessagePart.Text>()
                .first().text,
        ).jsonObject
    }

    @Test
    fun `a deep run in a chat starts in the background and returns at once`() {
        // Research upgrade R3.2 - a ~10 minute run must not hold the chat turn.
        val dao = FakeResearchRunDao()
        val started = mutableListOf<ResearchRequest>()
        var engineCalls = 0
        val tool = deepResearchTool(
            engine = engine(complete = { _, _, _, _ -> engineCalls++; null }),
            dao = dao,
            runRepository = AgentRunRepository(FakeAgentRunDao()),
            settings = settings,
            invocationContext = ToolInvocationContext(callerConversationId = "conv-1"),
            startInBackground = { started += it },
        )
        val env = invoke(tool, """{"question":"Compare X and Y","depth":"deep"}""")
        assertEquals("running", env["status"]!!.jsonPrimitive.content)
        assertEquals("true", env["background"]!!.jsonPrimitive.content)
        val request = started.single()
        assertEquals(env["run_id"]!!.jsonPrimitive.content, request.runUid)
        assertTrue(request.deep)
        assertEquals("conv-1", request.conversationId)
        assertEquals("Compare X and Y", request.question)
        assertEquals("running", dao.snapshot().single().status)
        // Nothing runs in the chat turn: no plan call, the worker does the research.
        assertEquals(0, engineCalls)
    }

    @Test
    fun `a deep run starts in the background at once, without waiting on a plan card`() {
        // The plan card waited for a tap inside the collapsed tool chip; a run nobody tapped
        // never started, and the owner saw nothing happen. The run now starts at once.
        val dao = FakeResearchRunDao()
        val started = mutableListOf<ResearchRequest>()
        var planAsked = false
        val tool = deepResearchTool(
            engine = engine(complete = { _, prompt, _, _ ->
                if (prompt.contains("plan of a deep web research run")) {
                    planAsked = true
                    """{"sub_questions":["running costs","efficiency"],"questions":["Which country?"]}"""
                } else {
                    null
                }
            }),
            dao = dao,
            runRepository = AgentRunRepository(FakeAgentRunDao()),
            settings = settings,
            invocationContext = ToolInvocationContext(callerConversationId = "conv-1"),
            startInBackground = { started += it },
        )
        val env = invoke(tool, """{"question":"Compare heat pumps and boilers","depth":"deep"}""")
        assertEquals("running", env["status"]!!.jsonPrimitive.content)
        assertEquals(1, started.size)
        assertEquals("running", dao.snapshot().single().status)
        assertTrue("no plan card to wait on", !planAsked)
    }

    @Test
    fun `the user's instructions travel with a deep run and reach an inline run's every step`() {
        val started = mutableListOf<ResearchRequest>()
        val background = deepResearchTool(
            engine = engine(complete = { _, _, _, _ -> null }),
            dao = FakeResearchRunDao(),
            runRepository = AgentRunRepository(FakeAgentRunDao()),
            settings = settings,
            invocationContext = ToolInvocationContext(callerConversationId = "conv-1"),
            startInBackground = { started += it },
        )
        invoke(background, """{"question":"Compare X and Y","depth":"deep","instructions":" As a table, 2024 only "}""")
        assertEquals("As a table, 2024 only", started.single().instructions)

        val prompts = mutableListOf<String>()
        val inline = buildTool(
            engine(
                complete = { _, prompt, _, _ ->
                    prompts += prompt
                    when {
                        prompt.contains("planning") -> """["q1"]"""
                        prompt.contains("cited research report") -> "REPORT [citation,a.com](ab12cd)"
                        else -> "NONE"
                    }
                },
                search = { _, _, _ -> listOf(ResearchSource("ab12cd", "A", "https://a.com/1", "a.com")) },
                read = { it.copy(text = "body") },
            ),
            FakeResearchRunDao(),
        )
        invoke(inline, """{"question":"Q","instructions":"As a table"}""")
        assertTrue(prompts.first { it.contains("planning") }.contains("How the user wants the answer: As a table"))
    }

    @Test
    fun `a standard run stays inline even when background runs are available`() {
        val dao = FakeResearchRunDao()
        val started = mutableListOf<ResearchRequest>()
        val tool = deepResearchTool(
            engine = happyEngine(),
            dao = dao,
            runRepository = AgentRunRepository(FakeAgentRunDao()),
            settings = settings,
            invocationContext = ToolInvocationContext(callerConversationId = "conv-1"),
            startInBackground = { started += it },
        )
        val env = invoke(tool, """{"question":"Q"}""")
        assertEquals("succeeded", env["status"]!!.jsonPrimitive.content)
        assertTrue(started.isEmpty())
    }

    @Test
    fun `research in an incognito chat leaves no record`() {
        // An incognito run was stored for 90 days, listed by research_history in any chat,
        // reused as the "earlier report" of later runs, and its question went to Agent activity.
        val dao = FakeResearchRunDao()
        val ledgerDao = FakeAgentRunDao()
        val started = mutableListOf<ResearchRequest>()
        val tool = deepResearchTool(
            engine = happyEngine(),
            dao = dao,
            runRepository = AgentRunRepository(ledgerDao),
            settings = settings,
            invocationContext = ToolInvocationContext(callerConversationId = "secret-chat", isEphemeral = true),
            startInBackground = { started += it },
        )

        val standard = invoke(tool, """{"question":"How does X work?"}""")
        val deep = invoke(tool, """{"question":"Compare X and Y","depth":"deep"}""")

        assertEquals("succeeded", standard["status"]!!.jsonPrimitive.content)
        assertTrue(standard["report_md"]!!.jsonPrimitive.content.contains("REPORT"))
        assertEquals("a deep run stays inline: no plan card, no background run", "succeeded", deep["status"]!!.jsonPrimitive.content)
        assertTrue(started.isEmpty())
        assertEquals(emptyList<Any>(), dao.snapshot())
        assertEquals(emptyList<Any>(), ledgerDao.snapshot())
    }

    @Test
    fun `research_digest runs a standard digest whatever the caller asks for`() {
        // research_digest is the unattended sibling and its schema has only "question", but it
        // forwarded the whole input: a scheduled job could ask for depth "deep" and 20 sources
        // and run a full deep research unattended.
        val many = (1..15).map { ResearchSource("s$it".padEnd(6, '0'), "T$it", "https://site$it.com/p", "site$it.com", text = "snippet $it") }
        val engine = engine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning") -> """["q1"]"""
                    prompt.contains("cited research report") -> "REPORT"
                    else -> "NONE"
                }
            },
            search = { _, _, _ -> many },
        )
        val digest = researchDigestTool(engine, FakeResearchRunDao(), AgentRunRepository(FakeAgentRunDao()), settings, ToolInvocationContext(callerConversationId = "conv-1"))

        val env = invoke(digest, """{"question":"Q","depth":"deep","max_sources":20}""")

        assertTrue(
            "a standard digest keeps the default cap of ${DeepResearchEngine.DEFAULT_MAX_SOURCES}",
            env["sources"]!!.jsonArray.size <= DeepResearchEngine.DEFAULT_MAX_SOURCES,
        )
    }

    @Test
    fun `a run shows its plan and the pages found and read while it works`() = runBlocking {
        // A background run showed one line of small text in a collapsed chip; the live card now
        // follows the plan, the pages found and the pages read as they happen.
        var duringWriting: me.rerere.rikkahub.data.ai.research.ResearchProgress? = null
        val live = engine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning") -> """["running costs","efficiency"]"""
                    prompt.contains("cited research report") -> {
                        duringWriting = me.rerere.rikkahub.data.ai.research.ResearchLive.current("run-live")
                        "REPORT [citation,a.com](ab12cd)"
                    }
                    else -> "NONE"
                }
            },
            search = { _, _, _ ->
                listOf(ResearchSource("ab12cd", "A", "https://a.com/1", "a.com"), ResearchSource("cd34ef", "B", "https://b.com/1", "b.com"))
            },
            read = { if (it.id == "ab12cd") it.copy(text = "body") else it.copy(readError = "blocked") },
        )
        val request = ResearchRequest(
            runUid = "run-live", question = "Q", maxSources = 10, deep = false,
            conversationId = null, preferredModelId = null, startedAt = 1L,
        )

        runPersistedResearch(live, FakeResearchRunDao(), AgentRunRepository(FakeAgentRunDao()), settings, request, null, true)

        val progress = duringWriting!!
        assertEquals(listOf("running costs", "efficiency"), progress.subQuestions)
        assertEquals(2, progress.found)
        assertEquals(1, progress.read)
        assertEquals(1, progress.unreadable)
        assertEquals(listOf("a.com", "b.com"), progress.recent.map { it.domain }.sorted())
        assertNull("cleared when the run ends", me.rerere.rikkahub.data.ai.research.ResearchLive.current("run-live"))
    }

    @Test
    fun `missing question is rejected`() {
        val env = invoke(buildTool(happyEngine(), FakeResearchRunDao()), "{}")
        assertEquals("missing_question", env["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `persisted sources keep only a bounded text preview`() {
        // Ten-lens 2026-10-11 L4-02 - full read texts (up to ~350KB/run) must not be
        // persisted into research_runs; a bounded preview is kept instead.
        val dao = FakeResearchRunDao()
        val longEngine = engine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning") -> """["q1"]"""
                    prompt.contains("cited research report") -> "REPORT [citation,a.com](ab12cd)"
                    else -> "NONE"
                }
            },
            search = { _, _, _ -> listOf(ResearchSource("ab12cd", "A", "https://a.com/1", "a.com")) },
            read = { it.copy(text = "x".repeat(50_000)) },
        )
        val env = invoke(buildTool(longEngine, dao), """{"question":"Q"}""")
        assertEquals("succeeded", env["status"]!!.jsonPrimitive.content)

        val persisted = dao.snapshot().single().sourcesJson!!
        assertTrue("preview present", persisted.contains("xxx"))
        assertTrue("full text trimmed (len=${persisted.length})", persisted.length < 5_000)
    }

    @Test
    fun `an external cancel persists a partial row before the ledger fails`() = runBlocking {
        // Ten-lens 2026-10-11 L4-04 - a loop-budget cancel used to lose every source.
        val dao = FakeResearchRunDao()
        val ledgerDao = FakeAgentRunDao()
        val slowEngine = engine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning") -> """["q1"]"""
                    else -> {
                        kotlinx.coroutines.delay(30_000)
                        null
                    }
                }
            },
            search = { _, _, _ -> listOf(ResearchSource("s1", "S", "https://a.com/1", "a.com")) },
            read = { it.copy(text = "t") },
        )
        val tool = buildTool(slowEngine, dao, ledgerDao)

        val outcome = kotlinx.coroutines.withTimeoutOrNull(400) {
            tool.execute(Json.parseToJsonElement("""{"question":"Q"}"""))
        }

        assertNull(outcome)
        val row = dao.snapshot().single()
        assertEquals("partial", row.status)
        assertEquals("cancelled_partial", row.error)
        assertTrue(row.sourcesJson!!.contains("s1"))
        assertEquals("failed", ledgerDao.snapshot().single().status)
    }

    @Test
    fun `happy run persists the report and books the ledger`() {
        val dao = FakeResearchRunDao()
        val ledgerDao = FakeAgentRunDao()
        val env = invoke(buildTool(happyEngine(), dao, ledgerDao), """{"question":"How does X work?"}""")

        assertEquals("succeeded", env["status"]!!.jsonPrimitive.content)
        assertTrue(env["report_md"]!!.jsonPrimitive.content.contains("REPORT"))
        assertEquals(1, env["sources"]!!.jsonArray.size)
        val runId = env["run_id"]!!.jsonPrimitive.content

        val row = dao.snapshot().single()
        assertEquals(runId, row.id)
        assertEquals("succeeded", row.status)
        assertEquals("conv-1", row.conversationId)
        assertTrue(row.reportMd!!.contains("REPORT"))
        assertTrue(row.sourcesJson!!.contains("ab12cd"))

        val ledger = ledgerDao.snapshot().single()
        assertEquals("research", ledger.kind)
        assertEquals("succeeded", ledger.status)
        assertTrue(ledger.metadataJson!!.contains("How does X work?"))
        assertTrue(ledger.metadataJson!!.contains("conv-1"))
    }

    @Test
    fun `failed synthesis marks both stores failed`() {
        val dao = FakeResearchRunDao()
        val ledgerDao = FakeAgentRunDao()
        val failedEngine = engine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning") -> """["q1"]"""
                    prompt.contains("cited research report") -> null
                    else -> "NONE"
                }
            },
            search = { _, _, _ -> listOf(ResearchSource("s1", "S", "https://a.com/1", "a.com")) },
            read = { it.copy(text = "t") },
        )
        val env = invoke(buildTool(failedEngine, dao, ledgerDao), """{"question":"Q"}""")

        assertEquals("failed", env["status"]!!.jsonPrimitive.content)
        assertEquals("synthesis_failed", env["error"]!!.jsonPrimitive.content)
        assertEquals("failed", dao.snapshot().single().status)
        assertEquals("failed", ledgerDao.snapshot().single().status)
    }

    @Test
    fun `partial budget surfaces a partial envelope and a partial row`() {
        val dao = FakeResearchRunDao()
        val ledgerDao = FakeAgentRunDao()
        val partialEngine = engine(
            complete = { _, prompt, _, _ -> if (prompt.contains("planning")) """["q1"]""" else "NONE" },
            search = { _, _, _ ->
                listOf(
                    ResearchSource("s1", "S1", "https://a.com/1", "a.com"),
                    ResearchSource("s2", "S2", "https://a.com/2", "a.com"),
                )
            },
            read = { source ->
                if (source.id == "s2") {
                    kotlinx.coroutines.delay(5_000)
                    source.copy(text = "late")
                } else {
                    source.copy(text = "ok")
                }
            },
            totalBudgetMs = 500,
        )
        val env = invoke(buildTool(partialEngine, dao, ledgerDao), """{"question":"Q"}""")

        assertEquals("partial", env["status"]!!.jsonPrimitive.content)
        assertEquals(true, env["partial"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("partial", dao.snapshot().single().status)
        // A partial run still counts as succeeded end-wise on the ledger (it returned data).
        assertEquals("succeeded", ledgerDao.snapshot().single().status)
    }

    @Test
    fun `a cancel after sources gathered keeps them as a partial row`() = runBlocking {
        val dao = FakeResearchRunDao()
        val ledgerDao = FakeAgentRunDao()
        val cancellingEngine = engine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning") -> """["q1"]"""
                    else -> throw kotlinx.coroutines.CancellationException("stopped")
                }
            },
            search = { _, _, _ -> listOf(ResearchSource("s1", "S", "https://a.com/1", "a.com")) },
            read = { it.copy(text = "t") },
        )
        val tool = buildTool(cancellingEngine, dao, ledgerDao)

        val outcome = runCatching { invoke(tool, """{"question":"Q"}""") }

        assertTrue(outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        // Ten-lens 05-P2 + 2026-10-11 L4-04: the cancel path must leave a TERMINAL record,
        // and a cancel AFTER sources were gathered keeps them as a partial row.
        val row = dao.snapshot().single()
        assertEquals("partial", row.status)
        assertEquals("cancelled_partial", row.error)
        assertTrue(row.sourcesJson!!.contains("s1"))
        assertEquals("failed", ledgerDao.snapshot().single().status)
    }

    @Test
    fun `a cancel before any source gathers leaves a failed row`() = runBlocking {
        val dao = FakeResearchRunDao()
        val ledgerDao = FakeAgentRunDao()
        val earlyCancelEngine = engine(
            complete = { _, prompt, _, _ -> if (prompt.contains("planning")) """["q1"]""" else null },
            search = { _, _, _ -> throw kotlinx.coroutines.CancellationException("stopped") },
        )
        val tool = buildTool(earlyCancelEngine, dao, ledgerDao)

        val outcome = runCatching { invoke(tool, """{"question":"Q"}""") }

        assertTrue(outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        val row = dao.snapshot().single()
        assertEquals("failed", row.status)
        assertEquals("cancelled", row.error)
        assertEquals("failed", ledgerDao.snapshot().single().status)
    }

    @Test
    fun `skipped stages are surfaced in the envelope`() {
        // dig 04 F8 - budget-skipped optional stages are reported, not silent.
        val result = me.rerere.rikkahub.data.ai.research.ResearchResult(
            status = me.rerere.rikkahub.data.ai.research.ResearchResult.STATUS_SUCCEEDED,
            reportMd = "R",
            sources = emptyList(),
            skippedStages = listOf("gap", "final_synthesis"),
        )
        val envelope = deepResearchEnvelope(result, "run1")
        assertTrue(envelope.contains("\"skipped_stages\""))
        assertTrue(envelope.contains("\"gap\""))
        assertTrue(envelope.contains("\"final_synthesis\""))
        val clean = deepResearchEnvelope(
            result.copy(skippedStages = emptyList()),
            "run1",
        )
        assertTrue(!clean.contains("skipped_stages"))
    }

    @Test
    fun `a deep run hands the worker a team - four by default, the user's count when asked - and half an hour`() {
        val started = mutableListOf<ResearchRequest>()
        val tool = deepResearchTool(
            engine = happyEngine(),
            dao = FakeResearchRunDao(),
            runRepository = AgentRunRepository(FakeAgentRunDao()),
            settings = settings,
            invocationContext = ToolInvocationContext(callerConversationId = "conv-1"),
            startInBackground = { started += it },
        )
        invoke(tool, """{"question":"Compare X and Y","depth":"deep"}""")
        invoke(tool, """{"question":"Compare X and Y","depth":"deep","workers":8}""")
        invoke(tool, """{"question":"Compare X and Y","depth":"deep","workers":99}""")

        assertEquals(listOf(4, 8, DeepResearchEngine.TEAM_MAX_WORKERS), started.map { it.workers })
        assertTrue(started.all { it.budgetMs == DEEP_BACKGROUND_BUDGET_MS })
        assertTrue(started.all { it.maxSources == DeepResearchEngine.TEAM_DEFAULT_READS })
    }

    @Test
    fun `a deep run inline is worked by a team too`() {
        val prompts = mutableListOf<String>()
        val tool = buildTool(
            engine(
                complete = { _, prompt, _, _ ->
                    prompts += prompt
                    if (prompt.contains("cited research report")) "REPORT [citation,a.com](ab12cd)" else null
                },
                search = { _, _, _ -> listOf(ResearchSource("ab12cd", "A", "https://a.com/1", "a.com")) },
                read = { it.copy(text = "body") },
            ),
            FakeResearchRunDao(),
        )
        invoke(tool, """{"question":"Compare X and Y","depth":"deep","workers":6}""")

        assertTrue(prompts.any { it.contains("leading a research team of 6 workers") })
    }

    @Test
    fun `a big run's result lists every page, with snippets kept to the cited and the first few`() {
        val sources = (1..150).map {
            ResearchSource("s%03d".format(it), "Page $it", "https://p$it.example/", "p$it.example", text = "snippet ".repeat(60))
        }
        val report = "Finding [citation,p7.example](s007). Another [citation,p120.example](s120)."
        val raw = deepResearchEnvelope(me.rerere.rikkahub.data.ai.research.ResearchResult("succeeded", report, sources), "run1")
        val listed = Json.parseToJsonElement(raw).jsonObject["sources"]!!.jsonArray.map { it.jsonObject }

        assertEquals(150, listed.size)
        val withSnippet = listed.filter { "snippet" in it }.map { it["id"]!!.jsonPrimitive.content }
        assertTrue("s007" in withSnippet && "s120" in withSnippet)
        assertTrue(withSnippet.size <= 40)
        assertTrue("envelope ${raw.length} chars", raw.length < 40_000)
    }

    @Test
    fun `a deep run never reads fewer pages than the team default, whatever max_sources says`() {
        val started = mutableListOf<ResearchRequest>()
        val tool = deepResearchTool(
            engine = happyEngine(),
            dao = FakeResearchRunDao(),
            runRepository = AgentRunRepository(FakeAgentRunDao()),
            settings = settings,
            invocationContext = ToolInvocationContext(callerConversationId = "conv-1"),
            startInBackground = { started += it },
        )
        invoke(tool, """{"question":"Compare X and Y","depth":"deep","max_sources":12}""")
        invoke(tool, """{"question":"Compare X and Y","depth":"deep","max_sources":120}""")

        assertEquals(listOf(DeepResearchEngine.TEAM_DEFAULT_READS, 120), started.map { it.maxSources })
    }
}
