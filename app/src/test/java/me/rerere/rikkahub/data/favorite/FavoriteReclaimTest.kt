package me.rerere.rikkahub.data.favorite

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * L03-02: starred rows are reclaimed by ref key when their conversation/node is deleted.
 * Behavior-tested through a hand-fake DAO (:app has no MockK); the delete-path wiring is
 * pinned by source scan (the repo's seam for repository plumbing).
 */
class FavoriteReclaimTest {

    private class FakeFavoriteDAO(
        var nodeIds: List<String> = emptyList(),
    ) : FavoriteDAO {
        val deletedRefKeys = mutableListOf<String>()
        var deleteCalls = 0

        override suspend fun upsert(favorite: FavoriteEntity) = Unit
        override fun listAll(): Flow<List<FavoriteEntity>> = flowOf(emptyList())
        override fun listByType(type: String): Flow<List<FavoriteEntity>> = flowOf(emptyList())
        override suspend fun getRefKeysByType(type: String): List<String> = emptyList()
        override suspend fun getFavoriteNodeIdsOfConversation(conversationId: String): List<String> = nodeIds
        override suspend fun getByRefKey(refKey: String): FavoriteEntity? = null
        override suspend fun existsByRefKey(refKey: String): Boolean = false
        override suspend fun deleteByRefKey(refKey: String): Int = 0
        override suspend fun deleteById(id: String): Int = 0
        override suspend fun deleteByRefKeys(refKeys: List<String>): Int {
            deleteCalls++
            deletedRefKeys += refKeys
            return refKeys.size
        }
    }

    @Test fun `conversation reclaim deletes exactly its node ref keys`() = runBlocking {
        val dao = FakeFavoriteDAO(nodeIds = listOf("node-a", "node-b"))
        FavoriteReclaim.forConversation(dao, "conv-1")
        assertEquals(listOf("node:conv-1:node-a", "node:conv-1:node-b"), dao.deletedRefKeys)
    }

    @Test fun `conversation reclaim with no favorites performs no delete`() = runBlocking {
        val dao = FakeFavoriteDAO(nodeIds = emptyList())
        FavoriteReclaim.forConversation(dao, "conv-1")
        assertEquals(0, dao.deleteCalls)
    }

    @Test fun `node reclaim targets the removed nodes`() = runBlocking {
        val dao = FakeFavoriteDAO()
        FavoriteReclaim.forNodes(dao, "conv-1", listOf("n1", "n2"))
        assertEquals(1, dao.deleteCalls)
        assertEquals(listOf("node:conv-1:n1", "node:conv-1:n2"), dao.deletedRefKeys)
    }

    @Test fun `empty node list skips the delete`() = runBlocking {
        val dao = FakeFavoriteDAO()
        FavoriteReclaim.forNodes(dao, "conv-1", emptyList())
        assertEquals(0, dao.deleteCalls)
    }

    @Test fun `large node lists chunk under the sqlite bind limit`() = runBlocking {
        val dao = FakeFavoriteDAO()
        FavoriteReclaim.forNodes(dao, "conv-1", (1..1200).map { "n$it" })
        assertEquals(3, dao.deleteCalls) // 500 + 500 + 200
        assertEquals(1200, dao.deletedRefKeys.size)
    }

    @Test fun `delete paths are wired to the reclaim helper`() {
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("FavoriteReclaim.forConversation(favoriteDAO"))
        assertTrue(repo.contains("FavoriteReclaim.forNodes(favoriteDAO, conversationId, chunk)"))
        val vm = File("src/main/java/me/rerere/rikkahub/ui/pages/favorite/FavoriteVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("conversationRepository.existsConversationById(ref.conversationId)"))
    }
}
