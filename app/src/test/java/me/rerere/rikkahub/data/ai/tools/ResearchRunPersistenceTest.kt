package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.research.DeepResearchEngine
import me.rerere.rikkahub.data.ai.research.ResearchRequest
import me.rerere.rikkahub.data.ai.research.ResearchResult
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A watched question re-runs on a schedule and should become a living report. The watch worker
 * starts each run with a fresh id and no row, and every write below was an UPDATE of a row that
 * did not exist: no report was ever saved, so no later run had an earlier one to build on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ResearchRunPersistenceTest {

    private lateinit var db: AppDatabase
    private val question = "battery pack price per kWh"
    private val prompts = mutableListOf<String>()
    private val recencies = mutableListOf<String?>()

    // The same scripted engine DeepResearchFactPathTest drives to a succeeded report.
    private val page = (1..60).joinToString("\n\n") { "Paragraph $it covers unrelated gardening routines." } +
        "\n\nThe pack price fell to 152 dollars per kWh in 2024, the survey found.\n\n" +
        (1..20).joinToString("\n\n") { "Closing paragraph $it about weather." }

    private val engine = DeepResearchEngine(
        complete = { _, prompt, _, _ ->
            prompts += prompt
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
        search = { _, _, recency ->
            recencies += recency
            listOf(ResearchSource(id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example"))
        },
        read = { it.copy(text = page) },
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun runWatched(runUid: String, windowSincePrior: Boolean = false) = runPersistedResearch(
        engine = engine,
        dao = db.researchRunDao(),
        runRepository = AgentRunRepository(db.agentRunDao()),
        settings = Settings(),
        request = ResearchRequest(runUid = runUid, question = question, maxSources = 5, deep = false, startedAt = System.currentTimeMillis()),
        renderReader = null,
        fetchEnabled = true,
        liveProgress = false,
        windowSincePrior = windowSincePrior,
    )

    @Test
    fun `a run that starts with no row still saves its report`() = runBlocking {
        val result = runWatched("watch-run-1")

        val row = db.researchRunDao().getById("watch-run-1")
        assertNotNull("the run was saved", row)
        assertEquals(result.status, row!!.status)
        assertTrue(row.reportMd.orEmpty().contains("Prices fell"))
    }

    @Test
    fun `the next run of the same question builds on the saved report`() = runBlocking {
        val first = runWatched("watch-run-1")
        assertEquals(first.error, ResearchResult.STATUS_SUCCEEDED, first.status)
        prompts.clear()

        runWatched("watch-run-2")

        assertTrue(
            "the writer was told what the earlier report said",
            prompts.any { it.contains("What changed since") },
        )
    }

    @Test
    fun `a watched re-run searches only the time since the earlier report`() = runBlocking {
        val first = runWatched("watch-run-1", windowSincePrior = true)
        assertEquals(first.error, ResearchResult.STATUS_SUCCEEDED, first.status)
        assertTrue("no earlier report, no window: $recencies", recencies.all { it == null })
        recencies.clear()

        runWatched("watch-run-2", windowSincePrior = true)

        // The earlier report is from today, so the searches keep to the last day.
        assertTrue(recencies.toString(), recencies.isNotEmpty() && recencies.all { it == "day" })
    }

    @Test
    fun `rows an incognito chat left before are purged, nothing else`() = runBlocking {
        fun chat(id: String, incognito: Boolean) = me.rerere.rikkahub.data.db.entity.ConversationEntity(
            id = id, assistantId = "a1", title = id, nodes = "[]", createAt = 1, updateAt = 1,
            chatSuggestions = "[]", isPinned = false, isEphemeral = incognito,
        )
        fun run(id: String, conversationId: String?) = me.rerere.rikkahub.data.db.entity.ResearchRunEntity(
            id = id, question = "q", status = "succeeded", conversationId = conversationId, createdAt = 1, updatedAt = 1,
        )
        db.conversationDao().insert(chat("secret", incognito = true))
        db.conversationDao().insert(chat("open", incognito = false))
        val runs = db.researchRunDao()
        runs.insert(run("r-secret", "secret"))
        runs.insert(run("r-open", "open"))
        runs.insert(run("r-orphan", "deleted-chat"))
        runs.insert(run("r-none", null))

        assertEquals(1, runs.deleteForIncognitoConversations())
        assertEquals(listOf("r-none", "r-open", "r-orphan"), runs.recent(10).map { it.id }.sorted())
    }

    @Test
    fun `a deep run whose row could not be written is not sent to the background`() = runBlocking {
        // The background worker ends a run whose row is gone, so a run sent there after a failed
        // insert (disk full) said "running in the background" and then never reported.
        val failingInsert = object : me.rerere.rikkahub.data.db.dao.ResearchRunDao by db.researchRunDao() {
            override suspend fun insert(run: me.rerere.rikkahub.data.db.entity.ResearchRunEntity) {
                throw IllegalStateException("disk full")
            }
        }
        val started = mutableListOf<ResearchRequest>()
        val tool = deepResearchTool(
            engine = engine,
            dao = failingInsert,
            runRepository = AgentRunRepository(db.agentRunDao()),
            settings = Settings(),
            invocationContext = ToolInvocationContext(callerConversationId = "conv-1"),
            startInBackground = { started += it },
        )
        val reply = tool.execute(kotlinx.serialization.json.Json.parseToJsonElement("""{"question":"$question","depth":"deep"}"""))
        assertTrue("not sent to the background", started.isEmpty())
        val text = (reply as List<*>).filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>().first().text
        assertTrue(text, !text.contains("\"background\":true"))
    }
}
