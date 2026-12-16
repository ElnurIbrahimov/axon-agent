package me.rerere.rikkahub.data.favorite

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.service.ChatService

/**
 * Stars ([favorite] true) or unstars one message node: the favorites list first, then the open
 * chat's copy of the node, so the chat shows the change at once. The app's action sheet and the
 * web companion both go through here.
 */
internal suspend fun setNodeFavorite(
    favorites: FavoriteRepository,
    chatService: ChatService,
    conversationId: Uuid,
    conversationTitle: String,
    node: MessageNode,
    favorite: Boolean,
) {
    if (favorite) {
        favorites.addNodeFavorite(
            NodeFavoriteTarget(
                conversationId = conversationId,
                conversationTitle = conversationTitle,
                nodeId = node.id,
                node = node,
            )
        )
    } else {
        favorites.removeNodeFavorite(conversationId, node.id)
    }
    chatService.updateConversationState(conversationId) { current ->
        current.copy(
            messageNodes = current.messageNodes.map { existing ->
                if (existing.id == node.id) existing.copy(isFavorite = favorite) else existing
            }
        )
    }
}
