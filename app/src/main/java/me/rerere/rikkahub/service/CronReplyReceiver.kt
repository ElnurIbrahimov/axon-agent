package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.cancelNotification
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Companion reach-out round - inline reply from a scheduled job's success notification.
 * The RemoteInput text is injected into the job's conversation as a user turn; the
 * existing generation pipeline (and its automatic foreground service) take over from
 * there. A reply aimed at a conversation that no longer exists is dropped silently -
 * resurrecting a deleted chat from a notification straggler is the exact failure the
 * persistence layer already refuses to allow.
 */
class CronReplyReceiver : BroadcastReceiver(), KoinComponent {

    private val chatService: ChatService by inject()
    private val conversationRepo: ConversationRepository by inject()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.e("CronReplyReceiver", "reply failed", e) },
    )

    override fun onReceive(context: Context, intent: Intent) {
        // Validate BEFORE cancelling: an unparseable intent used
        // to clear the chip and then drop the reply (the user watched their message vanish).
        val text = sanitizeReplyText(
            RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY_TEXT)
        )
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (text == null || conversationId == null) return

        // The chip has served its purpose the moment the user replies; clear it before the
        // (async) send so the shade never shows a stale "reply pending" chip.
        // jobId.hashCode() is negative roughly half the time, so `-1` as the
        // sentinel (and a >= 0 check) skipped the cancel for half the jobs; presence is
        // hasExtra, and any int is a valid notification id.
        if (intent.hasExtra(EXTRA_NOTIFICATION_ID)) {
            context.cancelNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))
        }

        val pending = goAsync()
        scope.launch {
            try {
                // Never touch the DB while a staged restore install is pending.
                me.rerere.rikkahub.bootRestoreGate.await()
                if (conversationRepo.existsConversationById(conversationId)) {
                    chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)), ownerTyped = true)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val KEY_REPLY_TEXT = "cron_reply_text"
        const val EXTRA_CONVERSATION_ID = "cron_reply_conversation_id"
        const val EXTRA_NOTIFICATION_ID = "cron_reply_notification_id"
    }
}

/**
 * Pure: null for blank input; trims; caps at [max] chars so a paste bomb typed into the
 * shade cannot be injected into the conversation verbatim.
 */
internal fun sanitizeReplyText(raw: CharSequence?, max: Int = 4_000): String? {
    val text = raw?.toString()?.trim().orEmpty()
    if (text.isEmpty()) return null
    return if (text.length <= max) text else text.take(max)
}
