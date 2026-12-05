package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * deep-10 06-F5 - user text bound to LIKE patterns must match literally: the escape
 * helper covers `%`, `_` and the escape character itself, and both DAOs declare ESCAPE
 * so a raw wildcard can never match everything.
 */
class SqlLikeEscapesTest {

    @Test
    fun `plain text passes through unchanged`() {
        assertEquals("hello world", escapeLikeWildcards("hello world"))
        assertEquals("", escapeLikeWildcards(""))
    }

    @Test
    fun `wildcards and the escape character are escaped`() {
        assertEquals("100\\%", escapeLikeWildcards("100%"))
        assertEquals("a\\_b", escapeLikeWildcards("a_b"))
        assertEquals("\\\\", escapeLikeWildcards("\\"))
        assertEquals("50\\%\\_off\\\\x", escapeLikeWildcards("50%_off\\x"))
    }

    @Test
    fun `conversation search declares ESCAPE and the repository escapes the keyword`() {
        val dao = File("src/main/java/me/rerere/rikkahub/data/db/dao/ConversationDAO.kt").readText().replace("\r\n", "\n")
        assertEquals(
            "every title search must read the wildcard as an escaped literal",
            6,
            Regex("LIKE '%' \\|\\| :searchText \\|\\| '%' ESCAPE").findAll(dao).count(),
        )
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        assertEquals(
            "every DAO search call must pass the escaped keyword",
            7,
            Regex("escapeLikeWildcards\\(").findAll(repo).count(),
        )
    }

    @Test
    fun `scheduled tag filter declares ESCAPE and the repository escapes the tag`() {
        val dao = File("src/main/java/me/rerere/rikkahub/data/db/dao/ScheduledJobDao.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("LIKE '%,' || :tag || ',%' ESCAPE"))
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/ScheduledJobRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("tag?.let(::escapeLikeWildcards)"))
    }
}
