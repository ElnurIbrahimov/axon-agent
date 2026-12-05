package me.rerere.rikkahub.data.repository

import java.io.File
import java.util.UUID
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.1.4 - read-path N+1 fixes.
 *
 * getRecentConversations and deleteConversationOfAssistant used to call loadMessageNodes
 * once per conversation (2 queries each: favorites + paged nodes), and the read path opened
 * a write-style transaction. The batch helper is pure over entities, so its grouping,
 * ordering, favorite marking and corruption policy are pinned here; source pins keep the
 * repository/DAO wired to the batch API.
 */
class ConversationReadPathBatchingTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun repoText() =
        repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")

    private fun node(conversationId: String, index: Int, messages: String = "[]"): MessageNodeEntity =
        MessageNodeEntity(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            nodeIndex = index,
            messages = messages,
            selectIndex = 0,
        )

    @Test
    fun `the batch groups by conversation in database order and marks favorites`() {
        val convA = UUID.randomUUID().toString()
        val convB = UUID.randomUUID().toString()
        val a1 = node(convA, 0)
        val a2 = node(convA, 1)
        val b1 = node(convB, 0)
        val favorite = setOf(Uuid.parse(a2.id), Uuid.parse(b1.id))

        val result = buildMessageNodesByConversation(listOf(a1, a2, b1), favorite)

        assertEquals(listOf(convA, convB), result.keys.toList())
        assertEquals(listOf(Uuid.parse(a1.id), Uuid.parse(a2.id)), result.getValue(convA).map { it.id })
        assertEquals(listOf(Uuid.parse(b1.id)), result.getValue(convB).map { it.id })
        assertFalse(result.getValue(convA)[0].isFavorite)
        assertTrue(result.getValue(convA)[1].isFavorite)
        assertTrue(result.getValue(convB)[0].isFavorite)
    }

    @Test
    fun `a corrupt row is dropped alone instead of failing the batch`() {
        val conv = UUID.randomUUID().toString()
        val good = node(conv, 0, messages = "[]")
        val corrupt = node(conv, 1, messages = "{not-json")
        val result = buildMessageNodesByConversation(listOf(good, corrupt), emptySet())
        assertEquals(listOf(Uuid.parse(good.id)), result.getValue(conv).map { it.id })
    }

    @Test
    fun `the read path uses one batch load instead of per-conversation loads`() {
        val src = repoText()
        // getRecentConversations: batch once, never loadMessageNodes inside the map.
        val recent = src.substringAfter("suspend fun getRecentConversations").substringBefore("fun getConversationsOfAssistant")
        assertTrue("recent list batches nodes", recent.contains("loadMessageNodesBatch(entities.map { it.id })"))
        assertFalse("no per-conversation node load", recent.contains("loadMessageNodes(entity.id)"))

        // deleteConversationOfAssistant: snapshot query + batch, no Flow collection.
        val delete = src.substringAfter("suspend fun deleteConversationOfAssistant")
            .substringBefore("fun conversationToConversationEntity")
        assertTrue(delete.contains("getConversationsOfAssistantOnce("))
        assertTrue(delete.contains("loadMessageNodesBatch("))
        assertFalse(delete.contains(".first()"))

        // loadMessageNodes: paged read stays, the read-path transaction is gone.
        val load = src.substringAfter("private suspend fun loadMessageNodes(")
            .substringBefore("private suspend fun saveMessageNodes")
        assertTrue(load.contains("getNodesOfConversationPaged"))
        assertFalse("read path must not wrap paged reads in withTransaction", load.contains("withTransaction"))

        // DAO: the batch/append queries actually exist.
        val nodeDao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/MessageNodeDAO.kt").readText().replace("\r\n", "\n")
        assertTrue(nodeDao.contains("getNodesOfConversations(conversationIds: List<String>)"))
        assertTrue(nodeDao.contains("IN (:conversationIds)"))
        val convDao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/ConversationDAO.kt").readText().replace("\r\n", "\n")
        assertTrue(convDao.contains("suspend fun getConversationsOfAssistantOnce(assistantId: String)"))
    }
}
