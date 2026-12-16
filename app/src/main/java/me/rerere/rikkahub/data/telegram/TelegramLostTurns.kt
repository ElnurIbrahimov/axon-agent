package me.rerere.rikkahub.data.telegram

import android.content.Context
import androidx.core.content.edit

/**
 * Telegram messages accepted and not yet dealt with, on disk. The poll loop saves the update offset
 * before it hands a message out (at most once), so a kill while his message was still held for the
 * rest of an album, waiting behind a running turn, downloading or being answered used to lose it
 * with no reply and no trace. A record left behind at the next start is a message that was lost:
 * [reportLostTurns] owns up to it.
 *
 * Plain preferences, only chat and message ids. [end] writes synchronously, so a message that was
 * dealt with is never reported lost; callers run it off the main thread.
 */
internal class TelegramLostTurns(context: Context) {

    data class Pending(val chatId: Long, val messageId: Long, val updateId: Long, val atMs: Long)

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(chatId: Long, messageId: Long) = "$chatId:$messageId"

    /**
     * His message [p] is accepted from now on (held, waiting its turn or being answered). Never
     * blocks: the record is in memory at once and on disk a moment later, so nothing waits for it.
     */
    fun begin(p: Pending) {
        prefs.edit { putString(key(p.chatId, p.messageId), "${p.updateId}:${p.atMs}") }
    }

    /** That message was dealt with (answered, failed, stopped, or given back with a notice): nothing was lost. */
    fun end(chatId: Long, messageId: Long) = endAll(chatId, listOf(messageId))

    /** [end] for several messages of one chat, in one write. */
    fun endAll(chatId: Long, messageIds: Collection<Long>) {
        if (messageIds.isEmpty()) return
        // Synchronous on purpose: a cleared record must be on disk before a kill can follow.
        prefs.edit(commit = true) { messageIds.forEach { remove(key(chatId, it)) } }
    }

    fun pending(): List<Pending> = prefs.all.mapNotNull { (key, value) ->
        val chatId = key.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
        val messageId = key.substringAfter(':').toLongOrNull() ?: return@mapNotNull null
        val raw = value as? String ?: return@mapNotNull null
        val updateId = raw.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
        val atMs = raw.substringAfter(':').toLongOrNull() ?: return@mapNotNull null
        Pending(chatId, messageId, updateId, atMs)
    }

    private companion object {
        const val PREFS = "telegram_pending_turns"
    }
}

/** A lost message older than this gets no notice at the next start: it is history by then. */
internal const val LOST_TURN_NOTICE_MAX_AGE_MS = 24L * 60 * 60 * 1000

/**
 * At a start of the bot: every message accepted by an earlier run of it ([startedAtMs]) that was
 * never dealt with was lost to a kill. Each chat is told once ([send] gets that chat's lost
 * messages, oldest first, to say how many and reply under the first); a chat whose notice could
 * not be sent keeps its records for the next start. Records from this run are live and are left
 * alone.
 */
internal suspend fun reportLostTurns(
    store: TelegramLostTurns,
    startedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    send: suspend (chatId: Long, lost: List<TelegramLostTurns.Pending>) -> Boolean,
) {
    val earlier = store.pending().filter { it.atMs < startedAtMs }
    for ((chatId, records) in earlier.groupBy { it.chatId }) {
        val (stale, lost) = records.partition { nowMs - it.atMs > LOST_TURN_NOTICE_MAX_AGE_MS }
        store.endAll(chatId, stale.map { it.messageId })
        if (lost.isNotEmpty() && send(chatId, lost.sortedBy { it.updateId })) {
            store.endAll(chatId, lost.map { it.messageId })
        }
    }
}
