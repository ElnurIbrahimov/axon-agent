package me.rerere.rikkahub.data.ai.memory.ideas

import android.app.Application
import androidx.room.Room
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.research.DeepResearchEngine
import me.rerere.rikkahub.data.ai.research.ResearchRequest
import me.rerere.rikkahub.data.ai.research.ResearchResult
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.ai.tools.runPersistedResearch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Memory plan 3.4 - new research meets his parked ideas: one judge call a run, one card per hit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IdeaRevivalTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private lateinit var ideas: IdeaMemory
    private lateinit var revival: IdeaRevival
    private val zone = ZoneId.of("Asia/Baku")
    private val now = LocalDateTime.of(2026, 11, 23, 10, 0).atZone(zone).toInstant().toEpochMilli()
    private val hour = 60L * 60 * 1000

    private val judged = mutableListOf<String>()
    private var answer: String? = null
    private val watched = mutableListOf<String>()

    private val looped = "User proposes a looped transformer reasoning core"
    private val loopedSource = "Looped transformers for reasoning\nLooped transformer layers improve reasoning depth at 7B scale."

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
        ideas = repo.ideas!!
        val watcher = object : IdeaWatcher {
            override suspend fun watch(question: String) {
                watched += question
            }

            override suspend fun unwatch(question: String) {
                watched -= question
            }
        }
        // As the app does: the repository's own IdeaMemory stops a watch when an idea leaves parked.
        ideas.bindWatcher(watcher)
        revival = IdeaRevival(
            beliefDao = db.beliefDao(),
            ideas = ideas,
            watcher = watcher,
            judge = { prompt ->
                judged += prompt
                answer
            },
            clock = { now },
            zone = zone,
        )
    }

    @After
    fun tearDown() = db.close()

    private suspend fun parked(text: String, reviveIf: String?, why: String? = "blocked for now"): Int {
        val id = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, text).id
        ideas.record(id, IdeaStatus.PARKED, why, reviveIf, IdeaOrigins.CHAT, "c1")
        return id
    }

    private fun view(id: Int, text: String, reviveIf: String) = IdeaView(
        memoryId = id,
        text = text,
        status = IdeaStatus.PARKED,
        statusReason = null,
        reviveIf = reviveIf,
        originType = IdeaOrigins.CHAT,
        originRef = "c1",
        parentMemoryId = null,
        createdAt = 0L,
        revivalHits = emptyList(),
    )

    @Test
    fun `the prefilter keeps at most three ideas with six sources each, all above the bar`() {
        val sources = (1..8).map { "Looped transformers for reasoning $it\nLooped transformer layers improve reasoning depth." } +
            "Gardening tips\nHow to grow tomatoes on a balcony."
        val parkedIdeas = (1..5).map { view(it, "$looped variant $it", "looped transformers reason well at 7B scale") }

        val picked = revivalCandidates(parkedIdeas, sources)

        assertEquals(IdeaRevival.MAX_IDEAS, picked.size)
        assertTrue(picked.all { it.sources.size == IdeaRevival.MAX_SOURCES_PER_IDEA })
        assertTrue(picked.none { candidate -> candidate.sources.any { it.startsWith("Gardening") } })
        assertTrue(revivalScore(looped, "Gardening tips\nHow to grow tomatoes on a balcony.") < IdeaRevival.PREFILTER_MIN)
        assertTrue(revivalScore(looped, loopedSource) >= IdeaRevival.PREFILTER_MIN)
        // One shared word is never enough.
        assertEquals(0.0, revivalScore(looped, "Transformer maintenance\nHow to service a power transformer."), 0.0)
        val unrelated = view(9, "User proposes a cheaper way to label medical images", "weak supervision matches expert labels")
        assertTrue(revivalCandidates(listOf(unrelated), sources).isEmpty())
    }

    @Test
    fun `one judge call per run, and a yes becomes the pending card once`() = runBlocking {
        val id = parked(looped, "looped transformers reason well at 7B scale", why = "no evidence it scales")
        val code = parked("User proposes looped transformer layers for code models", "looped transformer layers help code generation")
        answer = """{"ideas":[{"id":$id,"verdict":"yes","line":"Source 1 shows looped layers matching 7B baselines."},
                    {"id":$code,"verdict":"no","line":"Not about code."}]}"""

        revival.afterResearchRun("run-1", "looped transformers", "## Answer\nThey scale.", listOf(loopedSource))
        assertEquals(1, judged.size)
        assertTrue(judged.single(), judged.single().contains("IDEA $id: $looped"))
        assertTrue(judged.single(), judged.single().contains("Parked because: no evidence it scales"))
        assertTrue(judged.single(), judged.single().contains("IDEA $code:"))

        // The same run handed over again: no second call.
        revival.afterResearchRun("run-1", "looped transformers", "## Answer\nThey scale.", listOf(loopedSource))
        assertEquals(1, judged.size)

        val hit = ideas.idea(id)!!.revivalHits.single()
        assertEquals(RevivalHit("run-1", "yes", "Source 1 shows looped layers matching 7B baselines.", now), hit)
        assertTrue(ideas.idea(code)!!.revivalHits.isEmpty())
        assertEquals(now, db.beliefDao().getIdea(code)!!.lastCheckedAt)

        val card = revival.pendingCard(now)
        assertEquals(IdeaRevivalCard(id, looped, "Source 1 shows looped layers matching 7B baselines.", "run-1"), card)
        assertEquals("still up later that day", card, revival.pendingCard(now + 2 * hour))
        assertNull("seen: never again on a later day", revival.pendingCard(now + 24 * hour))
    }

    @Test
    fun `only parked ideas with a revival condition reach the judge`() = runBlocking {
        parked(looped, reviveIf = null)
        val active = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "User proposes looped transformer reasoning for agents").id
        ideas.record(active, IdeaStatus.ACTIVE, null, "looped transformers reason well", IdeaOrigins.CHAT, "c1")

        revival.afterResearchRun("run-1", "looped transformers", "report", listOf(loopedSource))

        assertTrue(judged.isEmpty())
        assertNull(revival.pendingCard(now))
    }

    @Test
    fun `incognito, failed and unfinished runs never reach the judge`() = runBlocking {
        parked(looped, "looped transformers reason well at 7B scale")
        val result = ResearchResult(
            status = ResearchResult.STATUS_SUCCEEDED,
            reportMd = "## Answer\nThey scale.",
            sources = listOf(
                ResearchSource(
                    id = "s1",
                    title = "Looped transformers for reasoning",
                    url = "https://a.example/looped",
                    domain = "a.example",
                    text = "Looped transformer layers improve reasoning depth at 7B scale.",
                ),
            ),
        )

        reviveIdeasAfterRun(revival, persist = false, runId = "r1", question = "q", result = result, inBackground = false)
        reviveIdeasAfterRun(revival, persist = true, runId = "r2", question = "q", result = result.copy(status = ResearchResult.STATUS_FAILED), inBackground = false)
        reviveIdeasAfterRun(revival, persist = true, runId = "r3", question = "q", result = result.copy(status = ResearchResult.STATUS_PARTIAL), inBackground = false)
        assertTrue(judged.isEmpty())

        reviveIdeasAfterRun(revival, persist = true, runId = "r4", question = "q", result = result, inBackground = false)
        assertEquals(1, judged.size)
    }

    @Test
    fun `a saved research run checks the parked ideas, an incognito one does not`() = runBlocking {
        parked("User proposes a battery survey dashboard", "a battery survey shows pack prices per kWh")

        research("incognito-run", persist = false)
        assertTrue("an incognito run leaves no trace, the idea check included", judged.isEmpty())

        val saved = research("saved-run", persist = true)
        assertEquals(saved.error, ResearchResult.STATUS_SUCCEEDED, saved.status)
        assertEquals(1, judged.size)
        assertTrue(judged.single(), judged.single().contains("Battery survey"))
    }

    @Test
    fun `watch for this turns the revival condition into a research watch, and back`() = runBlocking {
        val condition = "looped transformers reason well at 7B scale"
        val id = parked(looped, condition)
        val none = parked("User proposes looped transformer layers for code models", reviveIf = null)

        assertTrue(revival.watch(id))
        assertEquals(listOf(condition), watched)
        assertEquals(condition, ideas.idea(id)!!.watchQuestion)
        assertFalse("nothing to watch for", revival.watch(none))

        assertTrue(revival.unwatch(id))
        assertTrue(watched.isEmpty())
        assertNull(ideas.idea(id)!!.watchQuestion)
        assertFalse(revival.unwatch(id))
    }

    @Test
    fun `an idea revived from chat stops its watch`() = runBlocking {
        val loopedIf = "looped transformers reason well at 7B scale"
        val fromChat = parked(looped, loopedIf)
        assertTrue(revival.watch(fromChat))
        // The chat's extraction says it is active again (MemoryOpsApplier records it with its status).
        ideas.record(fromChat, IdeaStatus.ACTIVE, null, null, IdeaOrigins.CHAT, "c2")
        assertTrue(watched.isEmpty())
        assertNull(ideas.idea(fromChat)!!.watchQuestion)

        // The Today card's Revive goes through setStatus.
        val labelsIf = "weak supervision matches expert labels"
        val fromCard = parked("User proposes a cheaper way to label medical images", labelsIf)
        assertTrue(revival.watch(fromCard))
        ideas.setStatus(fromCard, IdeaStatus.ACTIVE, null, null)
        assertTrue(watched.isEmpty())

        // A re-mention without a status leaves a parked idea parked, and watched; a park keeps it too.
        val tidesIf = "tide gauges publish hourly open data"
        val still = parked("User proposes a tide-driven reminder for the fishing trips", tidesIf)
        assertTrue(revival.watch(still))
        ideas.record(still, IdeaStatus.ACTIVE, null, null, IdeaOrigins.CHAT, "c3", statusExplicit = false)
        ideas.setStatus(still, IdeaStatus.PARKED, "still blocked", null)
        assertEquals(listOf(tidesIf), watched)

        // Deleting the idea's memory stops it.
        assertTrue(repo.deleteMemory(still))
        assertTrue(watched.isEmpty())

        // An idea whose memory went for good some other way stops at the orphan prune.
        assertTrue(revival.watch(fromCard.also { ideas.setStatus(it, IdeaStatus.PARKED, null, null) }))
        assertEquals(listOf(labelsIf), watched)
        db.memoryDao().deleteMemory(fromCard)
        repo.pruneBeliefOrphans()
        assertTrue(watched.isEmpty())
    }

    @Test
    fun `a watched idea removed by a merge, a conflict or a wipe is unwatched at once`() = runBlocking {
        val mergedIf = "looped transformers reason well at 7B scale"
        val merged = parked(looped, mergedIf)
        val kept = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "User wants a recurrent reasoning core for the 7B model").id
        assertTrue(revival.watch(merged))
        assertTrue(repo.mergeDuplicate(removeId = merged, keepId = kept, scopeId = MemoryRepository.GLOBAL_MEMORY_ID))
        assertTrue("merged away: no weekly run for 30 days in the bin", watched.isEmpty())

        val lostIf = "weak supervision matches expert labels"
        val lost = parked("User proposes a cheaper way to label medical images", lostIf)
        val survivor = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "User dropped the medical labelling plan").id
        assertTrue(revival.watch(lost))
        assertTrue(repo.resolveConflict(survivorId = survivor, sourceId = lost, newContent = "User dropped the medical labelling plan for good"))
        assertTrue("conflict loser", watched.isEmpty())

        val wipedIf = "tide gauges publish hourly open data"
        val wiped = repo.addMemory("a1", "User proposes a tide-driven reminder for the fishing trips").id
        ideas.record(wiped, IdeaStatus.PARKED, "blocked", wipedIf, IdeaOrigins.CHAT, "c1")
        assertTrue(revival.watch(wiped))
        repo.deleteMemoriesOfAssistant("a1")
        assertTrue("wiped with the assistant's memories", watched.isEmpty())
    }

    // The scripted engine ResearchRunPersistenceTest drives to a succeeded report.
    private val page = (1..60).joinToString("\n\n") { "Paragraph $it covers unrelated gardening routines." } +
        "\n\nThe pack price fell to 152 dollars per kWh in 2024, the survey found.\n\n" +
        (1..20).joinToString("\n\n") { "Closing paragraph $it about weather." }

    private val engine = DeepResearchEngine(
        complete = { _, prompt, _, _ ->
            when {
                prompt.contains("planning web research") -> """["battery pack price"]"""
                prompt.contains("extracting evidence") ->
                    """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Battery pack prices fell to 152 USD/kWh in 2024."}]}"""
                prompt.contains("sufficient to answer") -> "NONE"
                prompt.contains("from checked evidence") ->
                    "## Answer\nPrices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone.\n\n## Follow-ups\n- Next?"
                prompt.contains("Check each claim") -> "1|S"
                else -> null
            }
        },
        search = { _, _, _ ->
            listOf(ResearchSource(id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example"))
        },
        read = { it.copy(text = page) },
    )

    private suspend fun research(runUid: String, persist: Boolean): ResearchResult = runPersistedResearch(
        engine = engine,
        dao = db.researchRunDao(),
        runRepository = AgentRunRepository(db.agentRunDao()),
        settings = Settings(),
        request = ResearchRequest(
            runUid = runUid,
            question = "battery pack price per kWh",
            maxSources = 5,
            deep = false,
            startedAt = System.currentTimeMillis(),
        ),
        renderReader = null,
        fetchEnabled = true,
        liveProgress = false,
        persist = persist,
        ideaRevival = revival,
    )

    @Test
    fun `the judge's answer is read strictly`() {
        val verdicts = parseRevivalVerdicts(
            """Here: {"ideas":[{"id":3,"verdict":"Partly","line":"  Closer,\n not there.  "},{"id":4,"verdict":"maybe","line":"x"},
               {"id":99,"verdict":"yes","line":"not a candidate"},{"verdict":"yes"}]}""",
            setOf(3, 4),
        )
        assertEquals(mapOf(3 to ("partly" to "Closer, not there.")), verdicts)
        assertTrue(parseRevivalVerdicts("no json", setOf(3)).isEmpty())
    }
}
