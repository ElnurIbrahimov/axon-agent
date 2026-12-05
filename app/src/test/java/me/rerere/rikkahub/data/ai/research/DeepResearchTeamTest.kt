package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** Deep research as a team: a lead plans focus areas, workers search and read them in parallel. */
class DeepResearchTeamTest {

    private val settings = Settings()

    /** A fake web: every search returns [perQuery] new pages, each holding one numbered fact. */
    private class World(val perQuery: Int = 25, val searchDelayMs: Long = 0, val readDelayMs: Long = 0) {
        val next = AtomicInteger(0)
        val queries: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        /** Item whose fact a page restates, by page number (a page states its own item unless told otherwise). */
        var itemOf: (page: Int) -> Int = { it }

        suspend fun search(query: String): List<ResearchSource> {
            queries += query
            val now = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(now, ::maxOf)
            try {
                if (searchDelayMs > 0) delay(searchDelayMs)
            } finally {
                inFlight.decrementAndGet()
            }
            return (1..perQuery).map {
                val n = next.incrementAndGet()
                ResearchSource(
                    id = "p%05d".format(n),
                    title = "Report number $n on ${query.take(40)}",
                    url = "https://site$n.example/page/$n",
                    domain = "site$n.example",
                    text = "Snippet $n",
                )
            }
        }

        suspend fun read(source: ResearchSource): ResearchSource {
            if (readDelayMs > 0) delay(readDelayMs)
            val page = source.id.removePrefix("p").toInt()
            val item = itemOf(page)
            return source.copy(text = "The measured value for item $item was ${item * 7} units in 2024, the record shows.")
        }
    }

    private fun factsFor(prompt: String): String {
        val item = Regex("""measured value for item (\d+)""").find(prompt)?.groupValues?.get(1) ?: return """{"facts":[]}"""
        val units = item.toInt() * 7
        return """{"facts":[{"passage":"P1","quote":"measured value for item $item was $units units","fact":"Item $item measured $units units in 2024."}]}"""
    }

    private fun plan(areas: Int) = (1..areas).joinToString(",", "[", "]") { a ->
        """{"area":"Area $a","kind":"general","queries":["area $a first search","area $a second search","area $a third search"]}"""
    }

    private fun engine(
        world: World,
        planReply: (String) -> String? = { plan(4) },
        gapReply: () -> String? = { "NONE" },
        prompts: MutableList<String> = Collections.synchronizedList(mutableListOf()),
        writerReserveMs: Long = DeepResearchEngine.TEAM_WRITER_TIMEOUT_MS,
        /** Answers a prompt before the defaults when it returns non-null. */
        extra: (String) -> String? = { null },
        sectioned: Boolean = false,
    ) = DeepResearchEngine(
        complete = { _, prompt, _, _ ->
            prompts += prompt
            extra(prompt) ?: reply(prompt, planReply, gapReply)
        },
        search = { _, query, _ -> world.search(query) },
        read = { world.read(it) },
        minGapBudgetMs = 0,
        minFactPathBudgetMs = 0,
        teamWriterReserveMs = writerReserveMs,
        sectionedWriting = sectioned,
    )

    private fun reply(
        prompt: String,
        planReply: (String) -> String? = { plan(4) },
        gapReply: () -> String? = { "NONE" },
    ): String? = when {
        prompt.contains("leading a research team") -> planReply(prompt)
        prompt.contains("planning web research") -> """["fallback one","fallback two","fallback three"]"""
        prompt.contains("extracting evidence") -> factsFor(prompt)
        prompt.contains("sufficient to answer") -> gapReply()
        prompt.contains("from checked evidence") -> "## Answer\nItem 1 measured 7 units [F1].\n\n## Open questions\nNone."
        prompt.contains("Check each claim") -> "1|S"
        else -> null
    }

    @Test
    fun `the app writes a big team run in one call until sectioned writing is measured`() = runBlocking {
        val prompts = Collections.synchronizedList(mutableListOf<String>())
        val world = World()
        val result = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                prompts += prompt
                reply(prompt)
            },
            search = { _, query, _ -> world.search(query) },
            read = { world.read(it) },
            minGapBudgetMs = 0,
            minFactPathBudgetMs = 0,
        ).run(settings, "How do the items compare?", maxSources = 100, workers = 4)

        assertTrue("a big run: ${result.facts.size} facts", result.facts.size >= SECTIONED_MIN_FACTS)
        assertFalse(prompts.any { it.contains("outlining a research report") })
        assertTrue(result.reportMd, result.reportMd.contains("Item 1 measured 7 units"))
    }

    @Test
    fun `a team finds hundreds of pages and reads far past the old 20-page cap`() = runBlocking {
        val world = World()
        val updates = Collections.synchronizedList(mutableListOf<ResearchProgressUpdate>())
        val result = engine(world).run(settings, "How do the items compare?", maxSources = 100, workers = 4, onProgress = { updates += it })

        assertEquals(ResearchResult.STATUS_SUCCEEDED, result.status)
        assertTrue("read ${result.sources.size}", result.sources.size > 40)
        assertTrue(result.sources.size <= 100)
        assertTrue("facts ${result.facts.size}", result.facts.size > 40)
        val found = updates.mapNotNull { it.found }.maxOrNull() ?: 0
        assertTrue("found $found", found >= 250)
    }

    @Test
    fun `the report says how wide the team searched`() = runBlocking {
        val result = engine(World()).run(settings, "How do the items compare?", maxSources = 100, workers = 4)

        assertTrue(result.reportMd, result.reportMd.contains("4 workers"))
        assertTrue(result.reportMd, result.reportMd.contains("300 pages found and screened"))
        assertTrue(result.reportMd, result.reportMd.contains("60 read in full"))
    }

    @Test
    fun `workers search their areas at the same time`() = runBlocking {
        val world = World(perQuery = 5, searchDelayMs = 150)
        engine(world).run(settings, "How do the items compare?", maxSources = 60, workers = 4)

        assertTrue("max searches at once ${world.maxInFlight.get()}", world.maxInFlight.get() >= 3)
        (1..4).forEach { a -> assertTrue(world.queries.toString(), "area $a third search" in world.queries) }
    }

    @Test
    fun `the user's worker count sets how many areas are planned and worked`() = runBlocking {
        val prompts = Collections.synchronizedList(mutableListOf<String>())
        val world = World(perQuery = 4)
        val result = engine(world, planReply = { plan(6) }, prompts = prompts)
            .run(settings, "How do the items compare?", maxSources = 100, workers = 6)

        assertTrue(prompts.any { it.contains("leading a research team of 6 workers") })
        assertEquals(6, result.sources.mapNotNull { it.forSubQuestion }.distinct().size)

        val many = Collections.synchronizedList(mutableListOf<String>())
        engine(World(perQuery = 2), prompts = many).run(settings, "q", maxSources = 40, workers = 50)
        assertTrue(many.any { it.contains("leading a research team of ${DeepResearchEngine.TEAM_MAX_WORKERS} workers") })
    }

    @Test
    fun `without a plan from the lead the sub-questions become the areas`() = runBlocking {
        val world = World(perQuery = 3)
        engine(world, planReply = { null }).run(settings, "How do the items compare?", maxSources = 40, workers = 4)

        assertEquals(listOf("fallback one", "fallback three", "fallback two"), world.queries.distinct().sorted())
    }

    @Test
    fun `follow-up rounds continue while they find new facts`() = runBlocking {
        val world = World(perQuery = 3)
        val calls = AtomicInteger(0)
        engine(world, gapReply = { val n = calls.incrementAndGet(); "follow-up $n a\nfollow-up $n b" })
            .run(settings, "How do the items compare?", maxSources = 150, workers = 4)

        assertEquals(DeepResearchEngine.TEAM_MAX_FOLLOW_UP_ROUNDS, calls.get())
        assertTrue(world.queries.toString(), "follow-up ${DeepResearchEngine.TEAM_MAX_FOLLOW_UP_ROUNDS} b" in world.queries)
    }

    @Test
    fun `follow-up rounds stop once they turn up nothing new`() = runBlocking {
        val world = World(perQuery = 3)
        // Round one reads 12 x 3 pages; every later page only restates item 1.
        world.itemOf = { page -> if (page > 36) 1 else page }
        val calls = AtomicInteger(0)
        engine(world, gapReply = { val n = calls.incrementAndGet(); "follow-up $n a\nfollow-up $n b" })
            .run(settings, "How do the items compare?", maxSources = 150, workers = 4)

        assertEquals(1, calls.get())
    }

    @Test
    fun `the live card hears what each worker is doing`() = runBlocking {
        val updates = Collections.synchronizedList(mutableListOf<ResearchProgressUpdate>())
        engine(World(perQuery = 4)).run(settings, "How do the items compare?", maxSources = 60, workers = 4, onProgress = { updates += it })

        val teams = updates.mapNotNull { it.workers }
        assertTrue(teams.isNotEmpty())
        assertEquals(listOf("Area 1", "Area 2", "Area 3", "Area 4"), teams.last().map { it.area })
        assertTrue(teams.last().all { it.state == LiveWorker.DONE })
        assertTrue(teams.last().sumOf { it.read } > 0)
        assertTrue(teams.any { team -> team.any { it.state == LiveWorker.READING } })
        assertTrue(updates.any { (it.facts ?: 0) > 0 })
    }

    @Test
    fun `a big team run is outlined and each section is written from only its own facts`() = runBlocking {
        val prompts = Collections.synchronizedList(mutableListOf<String>())
        val result = engine(World(), prompts = prompts, extra = { prompt ->
            when {
                prompt.contains("outlining a research report") ->
                    """{"answer_facts":["F1"],"sections":[{"heading":"Early items","facts":["F2","F3"]},{"heading":"Later items","facts":["F40","F41"]}],"follow_ups":["Which item grew most?"]}"""
                prompt.contains("This part: the answer") -> "Item 1 measured 7 units in 2024 [F1]."
                prompt.contains("This part: the section \"Early items\"") -> "Items 2 and 3 measured 14 and 21 units [F2][F3]."
                prompt.contains("This part: the section \"Later items\"") -> "Items 40 and 41 measured 280 and 287 units [F40][F41]."
                else -> null
            }
        }, sectioned = true).run(settings, "How do the items compare?", maxSources = 100, workers = 4)

        val report = result.reportMd
        val order = listOf("## Answer", "## Early items", "## Later items", "## Open questions", "## Follow-ups").map { report.indexOf(it) }
        assertTrue(report, order.all { it >= 0 } && order == order.sorted())
        assertTrue(report, report.contains("- Which item grew most?"))
        val early = prompts.single { it.contains("This part: the section \"Early items\"") }
        assertTrue(early.contains("F2 (") && early.contains("F3 ("))
        assertFalse("a section sees only its own facts", early.contains("F40 ("))
        assertFalse("no one-call writer when the sections came back", prompts.any { it.contains("from checked evidence") })
    }

    @Test
    fun `without a usable outline the team run writes its report in one call as before`() = runBlocking {
        val prompts = Collections.synchronizedList(mutableListOf<String>())
        val result = engine(World(), prompts = prompts, sectioned = true).run(settings, "How do the items compare?", maxSources = 100, workers = 4)
        assertTrue(prompts.any { it.contains("outlining a research report") })
        assertTrue(prompts.any { it.contains("from checked evidence") })
        assertTrue(result.reportMd, result.reportMd.contains("Item 1 measured 7 units"))
    }

    @Test
    fun `a team cut short by its budget still writes from what it read`() = runBlocking {
        val world = World(perQuery = 25, readDelayMs = 1_000)
        val result = engine(world, writerReserveMs = 1_500)
            .run(settings, "How do the items compare?", maxSources = 100, workers = 4, totalBudgetMsOverride = 4_000)

        assertTrue(result.reportMd, result.reportMd.contains("Answer"))
        assertFalse(result.status == ResearchResult.STATUS_FAILED)
        assertTrue("read ${result.sources.size}", result.sources.size < 60)
    }

    private fun checkpointed(world: World, prompts: MutableList<String>, reads: MutableList<String>) = DeepResearchEngine(
        complete = { _, prompt, _, _ ->
            prompts += prompt
            reply(prompt)
        },
        search = { _, query, _ -> world.search(query) },
        read = {
            reads += it.url
            world.read(it)
        },
        minGapBudgetMs = 0,
        minFactPathBudgetMs = 0,
    )

    @Test
    fun `a team run checkpoints its plan and each round`() = runBlocking {
        // R6.D2: a background deep run kept nothing, so a stopped run started over.
        val saved = Collections.synchronizedList(mutableListOf<ResearchCheckpoint>())
        checkpointed(World(), Collections.synchronizedList(mutableListOf()), Collections.synchronizedList(mutableListOf()))
            .run(settings, "How do the items compare?", maxSources = 60, workers = 4, checkpoint = { saved += it })

        assertEquals(0, saved.first().roundsDone)
        assertEquals(4, saved.first().areas.size)
        val afterRound = saved.first { it.roundsDone >= 1 }
        assertTrue(afterRound.facts.isNotEmpty())
        assertTrue(afterRound.sources.isNotEmpty())
        assertTrue(saved.last().searchDone)
    }

    @Test
    fun `a resumed team run keeps its plan, reads no page twice and numbers new facts on`() = runBlocking {
        // R6.D5: a rerun planned again and read the same pages again from the start.
        val saved = Collections.synchronizedList(mutableListOf<ResearchCheckpoint>())
        checkpointed(World(), Collections.synchronizedList(mutableListOf()), Collections.synchronizedList(mutableListOf()))
            .run(settings, "How do the items compare?", maxSources = 60, workers = 4, checkpoint = { saved += it })
        val afterRound = saved.first { it.roundsDone == 1 }

        val prompts = Collections.synchronizedList(mutableListOf<String>())
        val reads = Collections.synchronizedList(mutableListOf<String>())
        // A fresh fake web hands out the same pages again: a resume must not read them.
        val result = checkpointed(World(), prompts, reads)
            .run(settings, "How do the items compare?", maxSources = 60, workers = 4, resumeFrom = afterRound)

        assertFalse(prompts.any { it.contains("leading a research team") })
        val already = afterRound.sources.map { it.url }.toSet()
        assertTrue(reads.filter { it in already }.toString(), reads.none { it in already })
        val ids = result.facts.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.containsAll(afterRound.facts.map { it.id }))
    }

    @Test
    fun `a resumed run checkpoints at once with its resume counted`() = runBlocking {
        // A resumed run saved nothing until its next round ended, so an attempt that died the same
        // way each time restarted forever without ever counting toward the resume limit.
        val saved = Collections.synchronizedList(mutableListOf<ResearchCheckpoint>())
        checkpointed(World(), Collections.synchronizedList(mutableListOf()), Collections.synchronizedList(mutableListOf()))
            .run(settings, "How do the items compare?", maxSources = 60, workers = 4, checkpoint = { saved += it })
        // Stopped after planning: the resumed attempt's first round reads pages before it would save.
        val planned = saved.first { it.roundsDone == 0 }

        val reads = Collections.synchronizedList(mutableListOf<String>())
        val resumedSaves = Collections.synchronizedList(mutableListOf<Pair<ResearchCheckpoint, Int>>())
        checkpointed(World(), Collections.synchronizedList(mutableListOf()), reads)
            .run(
                settings, "How do the items compare?", maxSources = 60, workers = 4, resumeFrom = planned,
                checkpoint = { resumedSaves += it to reads.size },
            )

        val (first, readsBefore) = resumedSaves.first()
        assertEquals("saved before any page is read", 0, readsBefore)
        assertEquals(planned.roundsDone, first.roundsDone)
        assertEquals(planned.resumes + 1, first.resumes)
        assertTrue("the resumed round still reads", reads.isNotEmpty())
    }
}
