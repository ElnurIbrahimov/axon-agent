package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage

/** How long a sender's chat stays quiet before what they sent goes out as one message. */
internal const val INBOUND_QUIET_MS = 1_500L

/** The longest a batch waits from its first piece. */
internal const val INBOUND_MAX_WAIT_MS = 4_000L

/** The longest a batch holding album pieces waits: an album keeps waiting while it grows. */
internal const val INBOUND_ALBUM_MAX_WAIT_MS = 10_000L

/** A batch this big goes at once (an album holds at most 10). */
internal const val INBOUND_MAX_ITEMS = 20

/** A text this long was probably cut by the Telegram app at its 4096-character limit: the rest follows. */
internal const val SPLIT_HINT_CHARS = 3_900

/**
 * Whether [m] may wait in [TelegramInboundBatcher] at all: a message from a sender the allow-list
 * lets in ([isTelegramSenderAllowed]) that is not a command. A command (/stop above all) runs at
 * once, and a stranger is refused at once, exactly as before.
 */
internal fun holdsForBatch(m: TelegramIncomingMessage, whitelist: Set<Long>): Boolean {
    val sender = m.senderId ?: return false
    return !isTelegramCommand(m) && isTelegramSenderAllowed(sender, m.chatId, whitelist)
}

/**
 * Whether [m] is a slash command. An album's caption is a caption whatever it starts with: read as a
 * command, it split the album and its photos never reached the agent.
 */
internal fun isTelegramCommand(m: TelegramIncomingMessage): Boolean = m.mediaGroupId == null && m.text.startsWith("/")

/**
 * Whether more pieces of [m] are on their way, so it waits for them: an album piece, a text at the
 * length the Telegram app splits at, more pieces from the same sender and chat in this getUpdates
 * batch ([piecesInBatch] counts [m] too), or a batch of theirs already waiting. A lone ordinary
 * message goes at once.
 */
internal fun expectsMorePieces(m: TelegramIncomingMessage, piecesInBatch: Int, batchWaiting: Boolean): Boolean =
    m.mediaGroupId != null || m.text.length >= SPLIT_HINT_CHARS || piecesInBatch > 1 || batchWaiting

/**
 * One message from the pieces of one: every photo and attachment in the order they were sent, and
 * the texts joined (an album's caption rides on one of its pieces, a split text on each). Replies
 * go under the first piece.
 */
internal fun mergeIncoming(items: List<TelegramIncomingMessage>): TelegramIncomingMessage {
    val ordered = items.sortedBy { it.updateId }
    if (ordered.size == 1) return ordered.single()
    return ordered.first().copy(
        text = ordered.map { it.text }.filter { it.isNotEmpty() }.joinToString("\n\n"),
        photoFileIds = ordered.flatMap { it.photoFileIds },
        attachments = ordered.flatMap { it.attachments },
        senderName = ordered.firstNotNullOfOrNull { it.senderName },
        mediaGroupId = ordered.firstNotNullOfOrNull { it.mediaGroupId },
    )
}

/**
 * Holds a sender's messages in one chat for a moment, so the pieces of one thing reach the agent as
 * one message: an album (Telegram sends one update per photo, the caption on one of them), a long
 * text the Telegram app split into several messages, a few forwards sent together. Telegram's own
 * pieces otherwise each started a turn, and all but the first were turned away as "busy". Only a
 * message with more pieces expected waits here ([expectsMorePieces]); a lone one never does. Each new
 * piece restarts the [quietMs] wait; a batch never waits longer than [maxWaitMs] from its first
 * piece ([albumMaxWaitMs] while it holds album pieces), nor grows past [maxItems]. Batches are kept
 * per chat AND sender, so nobody's words ever ride on someone else's message.
 */
internal class TelegramInboundBatcher(
    private val scope: CoroutineScope,
    private val quietMs: Long = INBOUND_QUIET_MS,
    private val maxWaitMs: Long = INBOUND_MAX_WAIT_MS,
    private val albumMaxWaitMs: Long = INBOUND_ALBUM_MAX_WAIT_MS,
    private val maxItems: Int = INBOUND_MAX_ITEMS,
    /** Runs the merged message; [TelegramBotConfig] is the one the newest piece was judged against. */
    private val dispatch: suspend (TelegramBotConfig, TelegramIncomingMessage) -> Unit,
) {
    private class Batch(val startedAtMs: Long) {
        val items = mutableListOf<TelegramIncomingMessage>()
        lateinit var cfg: TelegramBotConfig
        var generation = 0
        var timer: Job? = null
    }

    private val batches = HashMap<Pair<Long, Long?>, Batch>()

    /** Whether [senderId]'s pieces in [chatId] are waiting now. */
    fun holds(chatId: Long, senderId: Long?): Boolean = synchronized(batches) { (chatId to senderId) in batches }

    /** Drops every batch waiting in [chatId] (/stop, /new, the bot removed): none of it runs. */
    fun drop(chatId: Long) {
        synchronized(batches) {
            val dropped = batches.keys.filter { it.first == chatId }
            dropped.forEach { key -> batches.remove(key)?.timer?.cancel() }
        }
    }

    /** Adds [m], judged against [cfg], to its sender's batch in its chat. */
    fun offer(cfg: TelegramBotConfig, m: TelegramIncomingMessage) {
        val key = m.chatId to m.senderId
        synchronized(batches) {
            val now = nowMs()
            val batch = batches.getOrPut(key) { Batch(now) }
            batch.items += m
            batch.cfg = cfg
            val generation = ++batch.generation
            val cap = if (batch.items.any { it.mediaGroupId != null }) albumMaxWaitMs else maxWaitMs
            val wait = if (batch.items.size >= maxItems) 0L else minOf(quietMs, cap - (now - batch.startedAtMs)).coerceAtLeast(0L)
            batch.timer?.cancel()
            batch.timer = scope.launch {
                delay(wait)
                val (items, latestCfg) = synchronized(batches) {
                    // A newer piece restarted the wait (its own timer sends the batch).
                    if (batch.generation != generation || batches[key] !== batch) return@launch
                    batches.remove(key)
                    batch.items.toList() to batch.cfg
                }
                dispatch(latestCfg, mergeIncoming(items))
            }
        }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000
}
