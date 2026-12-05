package me.rerere.rikkahub.videogen

import android.net.Uri
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.postLateMessage
import java.io.File
import kotlin.uuid.Uuid

/** How long a finished video waits for a reply still being written in its chat. */
internal const val VIDEO_POST_REPLY_WAIT_MS = 5L * 60 * 1000

/**
 * Posts a finished video into the chat that asked for it, as a Video part after a short note,
 * once (the same file already there is not posted again), and never into a deleted chat.
 */
internal suspend fun postVideoToChat(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    conversationId: Uuid,
    prompt: String,
    file: File,
    replyWaitMs: Long = VIDEO_POST_REPLY_WAIT_MS,
) {
    val url = Uri.fromFile(file).toString()
    val message = UIMessage.assistant("Your video is ready: ${prompt.take(120)}").let {
        it.copy(parts = it.parts + UIMessagePart.Video(url = url))
    }
    postLateMessage(chatService, conversationRepo, conversationId, message, replyWaitMs) { posted ->
        posted.parts.any { it is UIMessagePart.Video && it.url == url }
    }
}
