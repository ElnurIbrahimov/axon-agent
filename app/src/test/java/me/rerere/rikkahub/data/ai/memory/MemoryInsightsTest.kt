package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.MemoryRepository.Companion.GLOBAL_MEMORY_ID
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** D4 - nightly summaries: which names get one, and a deleted one staying gone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryInsightsTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun memory(id: Int, at: Long, tags: String? = null) =
        AssistantMemory(id = id, content = "m$id", createdAt = at, updatedAt = at, tags = tags)

    private fun group(name: String, sources: Int, insightAt: Long? = null, newestSource: Long = 100, dismissed: Boolean = false) =
        MemoryInsights.Group(
            entityId = name.length.toLong(),
            name = name,
            sources = (1..sources).map { memory(it, if (it == 1) newestSource else 10) },
            insight = insightAt?.let { memory(99, it, INSIGHT_TAG) },
            dismissed = dismissed,
        )

    @Test
    fun `a summary is due for 3 or more memories, and rewritten only when a source is newer`() {
        val jobs = MemoryInsights.jobs(
            listOf(
                group("Two", sources = 2),
                group("Kamran", sources = 3),
                group("Baku", sources = 5),
                group("Fresh", sources = 4, insightAt = 200, newestSource = 150),
                group("Stale", sources = 4, insightAt = 120, newestSource = 150),
                group("Dismissed", sources = 6, dismissed = true),
            ),
        )
        assertEquals(listOf("Baku", "Stale", "Kamran"), jobs.map { it.name })
        assertEquals(99, jobs.single { it.name == "Stale" }.insightId)
        assertNull(jobs.single { it.name == "Kamran" }.insightId)
    }

    @Test
    fun `the answer is read as one bounded text, NONE means none`() {
        assertEquals("Kamran is a close friend who often helps with the car.", MemoryInsights.parse("\"Kamran is a close friend who often helps with the car.\""))
        assertNull(MemoryInsights.parse("NONE"))
        assertNull(MemoryInsights.parse("None."))
        assertNull(MemoryInsights.parse("ok"))
        assertNull(MemoryInsights.parse("x".repeat(401)))
        assertTrue(isInsightMemory("travel,kind:insight"))
        assertFalse(isInsightMemory("kind:person"))
        assertEquals(emptyList<String>(), userTags("kind:insight"))
    }

    private suspend fun seedKamran(repo: MemoryRepository): AssistantMemory {
        for (text in listOf("Kamran fixed the car brakes", "Kamran lives in Sumgait", "Kamran's birthday is in May")) {
            val row = repo.addMemory(GLOBAL_MEMORY_ID, text)
            repo.attachEntities(row.id, GLOBAL_MEMORY_ID, listOf("Kamran"))
        }
        val first = repo.insightGroups(GLOBAL_MEMORY_ID).single()
        assertEquals(3, first.sources.size)
        val job = MemoryInsights.jobs(listOf(first)).single()
        return repo.saveInsight(GLOBAL_MEMORY_ID, job.name, job.insightId, MemoryInsights.content("Kamran", "A friend from Sumgait who helps with the car."))
    }

    @Test
    fun `a summary links to its name and never counts as one of its sources`() {
        val rig = ChatEngineRig().also { rig = it }
        val repo = rig.koin.get<MemoryRepository>()
        rig.drive {
            val insight = seedKamran(repo)
            val withInsight = repo.insightGroups(GLOBAL_MEMORY_ID).single()
            assertEquals(insight.id, withInsight.insight?.id)
            assertEquals("the summary is not one of its own sources", 3, withInsight.sources.size)
            assertTrue("nothing new since the summary", MemoryInsights.jobs(listOf(withInsight)).isEmpty())
        }
    }

    @Test
    fun `a summary the owner deletes stays gone, even after the bin is emptied`() {
        val rig = ChatEngineRig().also { rig = it }
        val repo = rig.koin.get<MemoryRepository>()
        rig.drive {
            val insight = seedKamran(repo)
            assertTrue(repo.deleteMemory(insight.id))
            assertTrue(repo.insightGroups(GLOBAL_MEMORY_ID).single().dismissed)
            repo.pruneTrash(nowMs = Long.MAX_VALUE / 2)
            val afterBinEmptied = repo.insightGroups(GLOBAL_MEMORY_ID).single()
            assertTrue("the bin emptied, the name stays marked", afterBinEmptied.dismissed)
            assertTrue(MemoryInsights.jobs(listOf(afterBinEmptied)).isEmpty())
        }
    }
}
