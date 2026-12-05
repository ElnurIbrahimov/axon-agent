package me.rerere.rikkahub.data.favorite

import me.rerere.rikkahub.data.db.dao.FavoriteDAO

/**
 * L03-02 - reclaim starred-message rows when their conversation or node is deleted. The
 * favorites table deliberately has no foreign key (it is generic across favorite types), so
 * every conversation/node delete path must clean up explicitly. Kept here, not inline in
 * ConversationRepository, so the ref-key math is unit-testable without a database.
 */
internal object FavoriteReclaim {

    /** SQLite's default bind-variable limit is 999; keep chunks well under it. */
    private const val REF_KEY_CHUNK = 500

    /** Delete every NODE-type favorite that points into [conversationId]. */
    suspend fun forConversation(favoriteDAO: FavoriteDAO, conversationId: String) {
        val nodeIds = favoriteDAO.getFavoriteNodeIdsOfConversation(conversationId)
        if (nodeIds.isEmpty()) return
        nodeIds.chunked(REF_KEY_CHUNK).forEach { chunk ->
            favoriteDAO.deleteByRefKeys(chunk.map { nodeId -> refKey(conversationId, nodeId) })
        }
    }

    /** Delete the NODE-type favorites for a specific set of removed nodes. */
    suspend fun forNodes(favoriteDAO: FavoriteDAO, conversationId: String, nodeIds: List<String>) {
        if (nodeIds.isEmpty()) return
        nodeIds.chunked(REF_KEY_CHUNK).forEach { chunk ->
            favoriteDAO.deleteByRefKeys(chunk.map { nodeId -> refKey(conversationId, nodeId) })
        }
    }

    private fun refKey(conversationId: String, nodeId: String): String =
        NodeFavoriteAdapter.buildRefKey(conversationId, nodeId)
}
