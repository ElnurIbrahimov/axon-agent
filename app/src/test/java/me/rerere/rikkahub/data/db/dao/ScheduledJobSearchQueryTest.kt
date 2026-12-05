package me.rerere.rikkahub.data.db.dao

import java.io.File
import me.rerere.rikkahub.utils.escapeLikeWildcards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Brief round - pins the scheduled-job search query: every LIKE arm declares a
 * single-character ESCAPE, the query is bounded, and the repository escapes the
 * user text before it reaches the DAO.
 */
class ScheduledJobSearchQueryTest {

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

    @Test
    fun `search query declares ESCAPE on every arm and bounds with LIMIT`() {
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/ScheduledJobDao.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("name LIKE '%' || :q || '%' ESCAPE '\\\\'"))
        assertTrue(dao.contains("prompt LIKE '%' || :q || '%' ESCAPE '\\\\'"))
        assertTrue(dao.contains("COALESCE(description,'') LIKE '%' || :q || '%' ESCAPE '\\\\'"))
        assertTrue(dao.contains("COALESCE(tags,'') LIKE '%' || :q || '%' ESCAPE '\\\\'"))
        assertTrue(dao.contains("ORDER BY createdAtMs DESC LIMIT :limit"))
    }

    @Test
    fun `repository escapes the user query before the DAO`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/ScheduledJobRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("dao.search(escapeLikeWildcards(query), limit)"))
    }

    @Test
    fun `escaped wildcards match literally instead of everything`() {
        // The failure mode this guards: a raw '%' would become LIKE '%%%' and match
        // every job regardless of the query text.
        assertEquals("\\%", escapeLikeWildcards("%"))
        assertEquals("a\\_b", escapeLikeWildcards("a_b"))
    }
}
