package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A full backup's database carries its own keyword index and message embeddings, so a restore no
 * longer throws them away and re-embeds the whole history: only a missing keyword index is
 * rebuilt, and embeddings are never wiped on that path. The smaller copy sent to Telegram leaves
 * both out (DatabaseBackup.scrubDerivedCaches): its empty keyword index is the "missing" case
 * rebuilt here, and the launch backfill re-embeds the recent window.
 */
class RestoreIndexDecisionTest {

    @Test
    fun `only a missing keyword index with chats to index is rebuilt`() {
        assertEquals(true, needsKeywordReindex(hasRows = false, conversations = 12))
        assertEquals(false, needsKeywordReindex(hasRows = true, conversations = 12))
        assertEquals(false, needsKeywordReindex(hasRows = false, conversations = 0))
        assertEquals(false, needsKeywordReindex(hasRows = true, conversations = 0))
    }

    @Test
    fun `the restore launch keeps the restored index and embeddings`() {
        val app = SourcePin.text("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")
        val start = app.indexOf("private fun rebuildMessageIndexAfterRestore()")
        val body = app.substring(start, app.indexOf("\n    }\n", start))
        assertTrue("the restore path rebuilds only what is missing", SourcePin.contains(body, "rebuildSearchIndexIfMissing()"))
        assertFalse("and never the full rebuild that resets embeddings", SourcePin.contains(body, "rebuildAllIndexes("))

        val repo = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt")
        val from = repo.indexOf("suspend fun rebuildSearchIndexIfMissing()")
        val rebuild = repo.substring(from, repo.indexOf("\n    }\n", from))
        assertFalse("embeddings are not wiped", SourcePin.contains(rebuild, "resetAll()"))
        assertTrue("incognito chats stay out of the index", SourcePin.contains(rebuild, "entity.isEphemeral"))
    }
}
