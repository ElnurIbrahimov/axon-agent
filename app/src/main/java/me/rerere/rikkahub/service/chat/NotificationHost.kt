package me.rerere.rikkahub.service.chat

import android.content.Context
import kotlin.uuid.Uuid

/**
 * What [ChatNotificationController] uses from the chat engine (B9, E3): the app context, the chat
 * as it stands and one display setting. Built by ChatService the way [RoomHost] is.
 */
internal interface NotificationHost {
    val context: Context

    /** The chat as it stands now (its live session, else the empty placeholder). */
    fun conversation(conversationId: Uuid): me.rerere.rikkahub.data.model.Conversation

    /** His "hide notification content on the lock screen" setting. */
    fun hidesContentOnLockScreen(): Boolean
}
