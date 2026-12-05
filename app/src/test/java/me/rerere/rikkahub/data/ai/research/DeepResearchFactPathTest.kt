package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R1.3-R1.5 - extraction, fact writing and claim checking inside the engine. */
class DeepResearchFactPathTest {

    private val settings = Settings()

    private val page = (1..60).joinToString("\n\n") { "Paragraph $it covers unrelated gardening routines." } +
        "\n\nThe pack price fell to 152 dollars per kWh in 2024, the survey found.\n\n" +
        (1..20).joinToString("\n\n") { "Closing paragraph $it about weather." }

    private val found = ResearchSource(id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example")

    private fun engine(
        extraction: String?,
        writer: String? = "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone.\n\n## Follow-ups\n- Next?",
        check: String? = "1|S",
        prompts: MutableList<String> = mutableListOf(),
        legacy: String = "LEGACY REPORT [citation,a.example](aa11aa)",
        beforeCheck: suspend () -> Unit = {},
        minClaimCheckBudgetMs: Long = DeepResearchEngine.MIN_CLAIM_CHECK_BUDGET_MS,
        minAnswerCheckBudgetMs: Long = DeepResearchEngine.MIN_ANSWER_CHECK_BUDGET_MS,
        onExtract: () -> Unit = {},
    ) = DeepResearchEngine(
        complete = { _, prompt, _, _ ->
            prompts += prompt
            when {
                prompt.contains("planning web research") -> """["battery pack price"]"""
                prompt.contains("extracting evidence") -> extraction.also { onExtract() }
                prompt.contains("sufficient to answer") -> "NONE"
                prompt.contains("from checked evidence") -> writer
                prompt.contains("Check each claim") -> check.also { beforeCheck() }
                prompt.contains("cited research report") -> legacy
                else -> null
            }
        },
        search = { _, _, _ -> listOf(found) },
        read = { it.copy(text = page) },
        minAnswerCheckBudgetMs = minAnswerCheckBudgetMs,
        minClaimCheckBudgetMs = minClaimCheckBudgetMs,
    )

    private val goodFacts =
        """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Battery pack prices fell to 152 USD/kWh in 2024."}]}"""

    @Test
    fun `facts are extracted, written from and cited back to their page`() = runBlocking {
        val result = engine(goodFacts).run(settings, "battery pack price per kWh")
        assertEquals(ResearchResult.STATUS_SUCCEEDED, result.status)
        assertEquals(1, result.facts.size)
        assertEquals("aa11aa", result.facts.single().sourceId)
        assertTrue(result.reportMd.contains("[citation,a.example](aa11aa)"))
        assertFalse(result.reportMd.contains("[F1]"))
        assertEquals(ClaimStats(checked = 1, supported = 1, corrected = 0, removed = 0), result.claims)
        assertTrue(result.reportMd.contains("Claims checked against their sources: 1"))
    }

    @Test
    fun `the claim graph steers a skeptic search, the writer hears the standing, and the report ends with a claim map`() = runBlocking {
        val prompts = mutableListOf<String>()
        val queries = mutableListOf<String>()
        val prior = PriorReport("old", "2026-10-30", "battery pack price", "- **Consensus** (77%) Prices fell to 139 USD/kWh")
        val result = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                prompts += prompt
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") -> goodFacts
                    prompt.contains("key claims that answer") ->
                        """{"claims":[{"text":"Pack prices fell to 152 USD/kWh in 2024","importance":3,"support":["F1"]}]}"""
                    prompt.contains("weakly supported claims") ->
                        """{"searches":[{"claim":"C1","query":"battery pack price 2024 overstated","stance":"refute"}]}"""
                    prompt.contains("from checked evidence") -> "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone."
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, query, _ -> queries += query; listOf(found) },
            read = { it.copy(text = page) },
        ).run(settings, "battery pack price per kWh", prior = prior)

        assertTrue(queries.toString(), "battery pack price 2024 overstated" in queries)
        val writerPrompt = prompts.first { it.contains("from checked evidence") }
        assertTrue(writerPrompt.contains("[single source] Pack prices fell to 152 USD/kWh in 2024"))
        assertTrue(writerPrompt.contains("'## What changed since 2026-10-30'"))
        assertTrue(result.reportMd, result.reportMd.contains("## Claim map"))
        assertTrue(result.reportMd, result.reportMd.contains("- **Single source** (54%) Pack prices fell to 152 USD/kWh in 2024 [citation,a.example](aa11aa)"))
        assertEquals(CLAIM_SINGLE_SOURCE, result.claimGraph.single().status)
    }

    @Test
    fun `an invented quote yields no facts and the original synthesis runs`() = runBlocking {
        val prompts = mutableListOf<String>()
        val invented = """{"facts":[{"passage":"P1","quote":"prices hit a record low of 99 dollars","fact":"Prices hit 99 USD/kWh."}]}"""
        val result = engine(invented, prompts = prompts).run(settings, "battery pack price per kWh")
        assertTrue(result.facts.isEmpty())
        assertTrue(result.reportMd.contains("LEGACY REPORT"))
        assertFalse(prompts.any { it.contains("from checked evidence") })
    }

    @Test
    fun `an unsupported sentence is removed and counted`() = runBlocking {
        val writer = "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1]. Prices will halve again next year [F1].\n\n" +
            "## Open questions\nNone.\n\n## Follow-ups\n- Next?"
        val result = engine(goodFacts, writer = writer, check = "1|S\n2|U").run(settings, "battery pack price per kWh")
        assertFalse(result.reportMd.contains("halve again"))
        assertTrue(result.reportMd.contains("152 USD/kWh"))
        assertEquals(1, result.claims?.removed)
    }

    @Test
    fun `the writer failing falls back to the original synthesis`() = runBlocking {
        val result = engine(goodFacts, writer = null).run(settings, "battery pack price per kWh")
        assertTrue(result.reportMd.contains("LEGACY REPORT"))
    }

    private val bracketWriter = "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1]. " +
        "Table [3] of the [2024] survey stores them in arr[0] [F1].\n\n## Open questions\nNone.\n\n## Follow-ups\n- Next?"

    @Test
    fun `bracketed numbers in a fact-based report are left as written`() = runBlocking {
        val result = engine(goodFacts, writer = bracketWriter, check = "1|S\n2|S").run(settings, "battery pack price per kWh")
        assertEquals(1, result.facts.size)
        assertTrue(result.reportMd.contains("Table [3] of the [2024] survey stores them in arr[0]"))
        assertTrue(result.reportMd.contains("[citation,a.example](aa11aa)"))
    }

    @Test
    fun `a report written from numbered sources still has its bare numbers resolved`() = runBlocking {
        val invented = """{"facts":[{"passage":"P1","quote":"prices hit a record low of 99 dollars","fact":"Prices hit 99 USD/kWh."}]}"""
        val result = engine(invented, legacy = "LEGACY REPORT says prices fell [1]. Nothing backs this [9].").run(settings, "battery pack price per kWh")
        assertTrue(result.facts.isEmpty())
        assertTrue(result.reportMd.contains("prices fell [citation,a.example](aa11aa)."))
        assertFalse(result.reportMd.contains("[9]"))
    }

    @Test
    fun `a cancelled run's partial keeps the fact report's bracketed numbers`() = runBlocking {
        val checking = CompletableDeferred<Unit>()
        var partial: ResearchResult? = null
        val engine = engine(goodFacts, writer = bracketWriter, beforeCheck = {
            checking.complete(Unit)
            awaitCancellation()
        })
        val run = launch { engine.run(settings, "battery pack price per kWh", onExternalCancel = { partial = it }) }
        checking.await()
        run.cancelAndJoin()
        val report = partial?.reportMd.orEmpty()
        assertTrue(report.contains("Table [3] of the [2024] survey stores them in arr[0]"))
        assertTrue(report.contains("[citation,a.example](aa11aa)"))
    }

    @Test
    fun `a run cut during the sentence check shows its draft only under the not-checked line`() = runBlocking {
        // R6.1: the unchecked draft used to be what a cut-short run published, unmarked.
        val checking = CompletableDeferred<Unit>()
        var partial: ResearchResult? = null
        val engine = engine(goodFacts, beforeCheck = {
            checking.complete(Unit)
            awaitCancellation()
        })
        val run = launch { engine.run(settings, "battery pack price per kWh", onExternalCancel = { partial = it }) }
        checking.await()
        run.cancelAndJoin()
        val report = partial?.reportMd.orEmpty()
        assertTrue(report, report.startsWith(UNCHECKED_DRAFT_NOTE.trim()))
        assertTrue(report, report.contains("152 USD/kWh"))
    }

    @Test
    fun `a report whose checks had no time says so in a plain line`() = runBlocking {
        // R6.2: a skipped check showed only in the JSON's skipped_stages.
        val result = engine(goodFacts, minClaimCheckBudgetMs = Long.MAX_VALUE, minAnswerCheckBudgetMs = Long.MAX_VALUE)
            .run(settings, "battery pack price per kWh")
        assertTrue(result.reportMd, result.reportMd.contains("Not checked, the run ran out of time"))
        assertTrue(result.reportMd, result.reportMd.contains("the sentences against their sources"))
        assertTrue(result.reportMd, result.reportMd.contains("the answer against the question"))
    }

    @Test
    fun `a refused key stops the run with the provider's message`() = runBlocking {
        // R6.4: every call failed quietly and the run ended as an empty or source-list report.
        val result = engine(goodFacts, onExtract = { throw ResearchProviderRefused("DeepSeek: insufficient balance") })
            .run(settings, "battery pack price per kWh")
        assertEquals(ResearchResult.STATUS_PARTIAL, result.status)
        assertEquals("provider_refused: DeepSeek: insufficient balance", result.error)
    }

    @Test
    fun `the provider's refusals, rate limits and other errors are told apart`() {
        fun http(code: Int, retryAfterMs: Long? = null) = me.rerere.ai.util.HttpException("status $code", code, retryAfterMs)
        assertEquals(ResearchCallFailure.Refused("DeepSeek: status 402"), researchCallFailure(http(402), "DeepSeek"))
        assertEquals(ResearchCallFailure.RetryAfter(12_000), researchCallFailure(http(429, 12_000), "DeepSeek"))
        assertEquals(ResearchCallFailure.GiveUp, researchCallFailure(http(500), "DeepSeek"))
        assertEquals(ResearchCallFailure.GiveUp, researchCallFailure(java.io.IOException("reset"), "DeepSeek"))
    }

    @Test
    fun `a run cut before its writer returns the facts it found, cited`() = runBlocking {
        // R6.D1: the partial of a run cut before writing was a bare list of links.
        val result = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") -> goodFacts
                    prompt.contains("key claims that answer") -> awaitCancellation()
                    prompt.contains("from checked evidence") -> awaitCancellation()
                    else -> null
                }
            },
            search = { _, _, _ -> listOf(found) },
            read = { it.copy(text = page) },
            minGapBudgetMs = 0,
            minFactPathBudgetMs = 0,
            // The fact stages may run past the run's own budget, so the budget cuts the run
            // while it still weighs claims, before the writer publishes anything.
            writerReserveMs = -60_000,
        ).run(settings, "battery pack price per kWh", totalBudgetMsOverride = 2_000)
        assertEquals(ResearchResult.STATUS_PARTIAL, result.status)
        assertTrue(result.reportMd, result.reportMd.contains("Battery pack prices fell to 152 USD/kWh in 2024"))
        assertTrue(result.reportMd, result.reportMd.contains("[citation,a.example](aa11aa)"))
        assertEquals(1, result.facts.size)
    }

    @Test
    fun `the extractor is shown the passage that answers, not the page top`() = runBlocking {
        val prompts = mutableListOf<String>()
        engine(goodFacts, prompts = prompts).run(settings, "battery pack price per kWh")
        val extraction = prompts.first { it.contains("extracting evidence") }
        assertTrue(extraction.contains("152 dollars per kWh"))
    }

    @Test
    fun `gap queries are parsed from lines and NONE stops`() {
        val engine = engine(goodFacts)
        assertEquals(emptyList<String>(), engine.parseGapQueries("NONE"))
        assertEquals(listOf("lfp cycle life", "battery install cost"), engine.parseGapQueries("1. lfp cycle life\n- \"battery install cost\"\n\n"))
        assertEquals(3, engine.parseGapQueries("a\nb\nc\nd").size)
    }

    @Test
    fun `the user's notes reach planning and writing, even one added mid-run`() = runBlocking {
        // Research upgrade R3.3 - plan answers and added instructions ride with the question.
        val prompts = mutableListOf<String>()
        var notes = "Focus on Europe."
        val result = engine(goodFacts, prompts = prompts).run(
            settings,
            "battery pack price per kWh",
            guidance = {
                // An instruction added once the plan is made: the writer must still see it.
                if (prompts.any { it.contains("planning web research") }) notes = "Focus on Europe.\nPrices in EUR."
                notes
            },
        )
        assertEquals(ResearchResult.STATUS_SUCCEEDED, result.status)
        assertTrue(prompts.first { it.contains("planning web research") }.contains("Focus on Europe."))
        val writer = prompts.first { it.contains("from checked evidence") }
        assertTrue(writer.contains("Focus on Europe."))
        assertTrue(writer.contains("Prices in EUR."))
    }

    @Test
    fun `slow claim stages leave the writer its time`() = runBlocking {
        // The claim graph and the gap rounds had no budget of their own and the writer always
        // asked for its full 150 s, so on a slow run the overall deadline fired mid-writing and the
        // owner got a bare list of sources instead of an answer.
        val result = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") -> goodFacts
                    prompt.contains("key claims that answer") -> { kotlinx.coroutines.delay(60_000); null }
                    prompt.contains("from checked evidence") -> "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1]."
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, _, _ -> listOf(found) },
            read = { it.copy(text = page) },
            totalBudgetMs = 4_000,
            minGapBudgetMs = 0,
            minFactPathBudgetMs = 0,
            writerReserveMs = 1_500,
        ).run(settings, "battery pack price per kWh")

        // The bare-sources fallback carries an "## Answer" heading too, so look for the writer's text.
        assertTrue(result.reportMd, result.reportMd.contains("Pack prices fell to 152 USD/kWh"))
        assertFalse(result.reportMd, result.reportMd.contains("budget ran out before a report could be written"))
    }

    @Test
    fun `a standard run keeps its writer and both checks' time`() {
        // Only the writer's 150 s was kept back: on a slow run the writer took all of it and the
        // sentence check and the answer check were skipped while the run read "succeeded". The answer
        // check only starts with its 150 s gate left, so that gate is what is kept, not its 120 s timeout.
        assertEquals(150_000L + 60_000L + 150_000L, DeepResearchEngine.STANDARD_RESERVE_MS)
        assertEquals(
            DeepResearchEngine.SYNTHESIS_TIMEOUT_MS + DeepResearchEngine.CLAIM_CHECK_TIMEOUT_MS + DeepResearchEngine.MIN_ANSWER_CHECK_BUDGET_MS,
            DeepResearchEngine.STANDARD_RESERVE_MS,
        )
        assertEquals(DeepResearchEngine.STANDARD_RESERVE_MS, factStagesReserveMs(DeepResearchEngine.STANDARD_RESERVE_MS, leftMs = 20 * 60_000L))
    }

    @Test
    fun `a deep team run keeps its writer and both checks' time`() {
        // The team writer may take 300 s and the sentence check 60 s; with only the answer check's
        // 120 s timeout left after them, its 150 s gate skipped it. The gate is what is kept.
        assertEquals(300_000L + 60_000L + 150_000L, DeepResearchEngine.TEAM_WRITER_RESERVE_MS)
        assertEquals(
            DeepResearchEngine.TEAM_WRITER_TIMEOUT_MS + DeepResearchEngine.CLAIM_CHECK_TIMEOUT_MS + DeepResearchEngine.MIN_ANSWER_CHECK_BUDGET_MS,
            DeepResearchEngine.TEAM_WRITER_RESERVE_MS,
        )
    }

    @Test
    fun `the reserve never takes more than half the run`() {
        assertEquals(4 * 60_000L, factStagesReserveMs(DeepResearchEngine.STANDARD_RESERVE_MS, leftMs = 8 * 60_000L))
        assertEquals("a test seam below half is kept", 1_500L, factStagesReserveMs(1_500L, leftMs = 4_000L))
    }

    @Test
    fun `round one's overflow never takes the room kept for later rounds`() = runBlocking {
        // Round-one pages read after the table met its 70% cap were left unextracted; the gap round's
        // catch-up extraction then pulled them in, and the answer check's page found no room.
        fun item(n: Int) = "Widget W$n costs $n dollars."
        val roundOne = (1..10).map { p -> ResearchSource(id = "c${p}c${p}c$p", title = "Catalog $p", url = "https://c$p.example/list", domain = "c$p.example") }
        val skeptic = ResearchSource(id = "sk11sk", title = "Skeptic review", url = "https://skeptic.example/r", domain = "skeptic.example")
        val official = ResearchSource(id = "of22of", title = "Official records", url = "https://records.example/r", domain = "records.example")
        val itemQuote = Regex("""W(\d+) costs \1 dollars""")
        val failed = """{"conditions":[{"text":"the widget price","verdict":"not_met","facts":["F1"]}],"alternative":"","searches":["widget official records"]}"""
        val met = """{"conditions":[{"text":"the widget price","verdict":"met","facts":["F1"]}],"alternative":"","searches":[]}"""
        var checks = 0
        val result = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["widget prices"]"""
                    prompt.contains("extracting evidence") -> itemQuote.findAll(prompt).map { it.value }.distinct().joinToString(",", """{"facts":[""", "]}") { quote ->
                        """{"passage":"P1","quote":"$quote","fact":"Widget $quote."}"""
                    }
                    prompt.contains("key claims that answer") -> null
                    prompt.contains("sufficient to answer") -> "widget skeptic review"
                    prompt.contains("checking a research answer") -> if (checks++ == 0) failed else met
                    prompt.contains("from checked evidence") -> "## Answer\nWidget prices vary [F1].\n\n## Open questions\nNone."
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, query, _ ->
                when {
                    "skeptic" in query -> listOf(skeptic)
                    "official" in query -> listOf(official)
                    else -> roundOne
                }
            },
            read = { source ->
                val page = roundOne.indexOfFirst { it.id == source.id } + 1
                // Round-one pages arrive one after another, so the cap is met part-way through them.
                if (page > 0) kotlinx.coroutines.delay(page * 40L)
                source.copy(
                    text = when (source.id) {
                        skeptic.id -> item(7001)
                        official.id -> item(9001)
                        else -> (1..12).joinToString("\n\n") { item(page * 100 + it) }
                    },
                )
            },
            minGapBudgetMs = 0,
            minFactPathBudgetMs = 0,
            minAnswerCheckBudgetMs = 0,
            minClaimCheckBudgetMs = 0,
        ).run(settings, "widget prices", maxSources = 10)

        val bySource = result.facts.groupBy { it.sourceId }
        assertEquals("round one keeps to its 70% cap", 84, roundOne.sumOf { bySource[it.id]?.size ?: 0 })
        assertTrue("the gap round's page lands: ${result.facts.size}", bySource.containsKey(skeptic.id))
        assertTrue("the answer check's page lands: ${result.facts.size}", bySource.containsKey(official.id))
    }

    // ----- The answer check -----

    private val allMet = """{"conditions":[{"text":"the pack price in 2024","verdict":"met","facts":["F1"]}],"alternative":"","searches":[]}"""

    /** A run whose model answers the answer check with [checks] in turn (null once they run out). */
    private fun checkedEngine(
        checks: List<String?>,
        prompts: MutableList<String>,
        queries: MutableList<String>,
        minAnswerCheckBudgetMs: Long = 0,
    ): DeepResearchEngine {
        var checkCalls = 0
        var writerCalls = 0
        val official = ResearchSource(id = "bb22bb", title = "Official price records", url = "https://b.example/records", domain = "b.example")
        return DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                prompts += prompt
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") -> goodFacts
                    prompt.contains("checking a research answer") -> checks.getOrNull(checkCalls++)
                    prompt.contains("from checked evidence") -> if (writerCalls++ == 0) {
                        "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone."
                    } else {
                        "## Answer\nThe records show pack prices of 152 USD/kWh for 2024 [F1].\n\n## Open questions\nNone."
                    }
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, query, _ ->
                queries += query
                if (query.contains("records")) listOf(official) else listOf(found)
            },
            read = { it.copy(text = page) },
            minAnswerCheckBudgetMs = minAnswerCheckBudgetMs,
        )
    }

    @Test
    fun `the answer is checked against the question and the report says how it held up`() = runBlocking {
        val prompts = mutableListOf<String>()
        val queries = mutableListOf<String>()
        val result = checkedEngine(listOf(allMet), prompts, queries).run(settings, "battery pack price per kWh in 2024")

        val check = prompts.single { it.contains("checking a research answer") }
        assertTrue("the check sees the drafted answer", check.contains("Pack prices fell to 152 USD/kWh in 2024 [F1]"))
        assertTrue(result.reportMd, result.reportMd.contains("Answer checked against 1 condition of the question: 1 met."))
        assertEquals(AnswerCheckStats(conditions = 1, met = 1), result.answerCheck)
        assertEquals("a met answer needs no more searching", listOf("battery pack price"), queries)
        assertEquals(1, prompts.count { it.contains("from checked evidence") })
    }

    @Test
    fun `an answer that fails a condition gets the check's searches and one more draft`() = runBlocking {
        val prompts = mutableListOf<String>()
        val queries = mutableListOf<String>()
        val failed = """{"conditions":[{"text":"the pack price in 2024","verdict":"not_met","facts":["F1"]}],""" +
            """"alternative":"","searches":["battery pack price 2024 official records"]}"""
        val result = checkedEngine(listOf(failed, allMet), prompts, queries).run(settings, "battery pack price per kWh in 2024")

        assertTrue(queries.toString(), "battery pack price 2024 official records" in queries)
        assertTrue("the new page was read", result.sources.any { it.id == "bb22bb" && it.wasRead() })
        val writers = prompts.filter { it.contains("from checked evidence") }
        assertEquals("exactly one more draft", 2, writers.size)
        assertTrue(writers[1], writers[1].contains("the pack price in 2024: not met"))
        assertEquals("the claim check runs on the new draft too", 2, prompts.count { it.contains("Check each claim") })
        assertTrue(result.reportMd, result.reportMd.contains("The records show pack prices"))
        assertFalse(result.reportMd, result.reportMd.contains("Pack prices fell to 152"))
        assertTrue("the closing line reflects the second check", result.reportMd.contains("1 condition of the question: 1 met."))
    }

    @Test
    fun `an unconfirmed condition with nothing new found keeps the first draft and says what is open`() = runBlocking {
        val prompts = mutableListOf<String>()
        val queries = mutableListOf<String>()
        val open = """{"conditions":[{"text":"the pack price in 2024","verdict":"unknown","facts":[]}],"alternative":"","searches":[]}"""
        val result = checkedEngine(listOf(open), prompts, queries).run(settings, "battery pack price per kWh in 2024")

        assertEquals(1, prompts.count { it.contains("from checked evidence") })
        assertTrue(result.reportMd, result.reportMd.contains("0 met; not confirmed: the pack price in 2024."))
        assertEquals(AnswerCheckStats(conditions = 1, met = 0, unresolved = listOf("the pack price in 2024")), result.answerCheck)
    }

    @Test
    fun `no reply from the checker leaves the report as written`() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = checkedEngine(listOf(null), prompts, mutableListOf()).run(settings, "battery pack price per kWh in 2024")
        assertFalse(result.reportMd, result.reportMd.contains("Answer checked against"))
        assertEquals(null, result.answerCheck)
        assertEquals(1, prompts.count { it.contains("from checked evidence") })
    }

    @Test
    fun `with too little time left the answer check is skipped and reported`() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = checkedEngine(listOf(allMet), prompts, mutableListOf(), minAnswerCheckBudgetMs = Long.MAX_VALUE)
            .run(settings, "battery pack price per kWh in 2024")
        assertFalse(prompts.any { it.contains("checking a research answer") })
        assertTrue(result.skippedStages.toString(), "answer_check" in result.skippedStages)
    }
}
