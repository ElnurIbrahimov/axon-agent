package me.rerere.rikkahub.data.timeline

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral coverage for the timeline merge (order, failure isolation, per-source
 * limit) plus the DI wiring pin. The DAO adapters are thin projections, verified by
 * compilation against the real DAOs.
 */
class TimelineRepositoryTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun event(id: String, ts: Long) = TimelineEvent(
        id = id,
        kind = TimelineKind.CHAT,
        title = id,
        snippet = "",
        timestampMs = ts,
        target = TimelineTarget.Memory,
    )

    @Test
    fun `merges every source in reverse chronological order`() = runBlocking {
        val repo = TimelineRepository(
            TimelineSourceList(listOf(
                TimelineSource { listOf(event("a", 100), event("b", 300)) },
                TimelineSource { listOf(event("c", 200)) },
            ))
        )
        assertEquals(listOf("b", "c", "a"), repo.recent().map { it.id })
    }

    @Test
    fun `a failing source degrades to empty without hiding the others`() = runBlocking {
        val repo = TimelineRepository(
            TimelineSourceList(listOf(
                TimelineSource { throw IllegalStateException("boom") },
                TimelineSource { listOf(event("ok", 1)) },
            ))
        )
        assertEquals(listOf("ok"), repo.recent().map { it.id })
    }

    @Test
    fun `limit per source is passed through`() = runBlocking {
        val seen = mutableListOf<Int>()
        val repo = TimelineRepository(
            TimelineSourceList(listOf(TimelineSource { limit -> seen += limit; emptyList() }))
        )
        repo.recent(limitPerSource = 7)
        assertEquals(listOf(7), seen)
    }

    @Test
    fun `repository is wired with every source`() {
        val module = repoFile("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt").readText().replace("\r\n", "\n")
        assertTrue(module.contains("TimelineRepository("))
        for (factory in listOf("conversations", "memories", "artifacts", "research", "runs", "jobs")) {
            assertTrue("missing $factory", module.contains("TimelineSources.$factory(get())"))
        }
    }

    @Test
    fun `the timeline shows no profile row as a memory`() {
        // The daily profile is a memory row in a "profile:" pool; it showed up as a new memory every day.
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/MemoryDAO.kt").readText()
        val query = dao.lines().first { it.contains("SELECT * FROM memoryentity") && it.contains("COALESCE(updated_at, created_at, 0) DESC") }
        assertTrue(query, query.contains("WHERE assistant_id NOT LIKE 'profile:%'"))
        val repository = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText()
        assertTrue("the prefix the query skips", repository.contains("PROFILE_SCOPE_PREFIX = \"profile:\""))
    }
}
