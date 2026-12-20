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
 * The one reply in a chat whose [held] pieces [command] dropped ([TelegramInboundBatcher.drop]): which
 * messages were not processed, so they can be sent again. An album is one line.
 */
internal fun heldNotProcessedText(held: List<TelegramIncomingMessage>, command: String): String {
    val messages = held.sortedBy { it.updateId }
        .groupBy { piece -> piece.mediaGroupId?.let { "album:$it" } ?: "message:${piece.updateId}" }
        .values
    return buildString {
        append("⚠️ ").append(command).append(" came while ")
        append(if (messages.size == 1) "this message was" else "these messages were")
        append(" still being collected, so ")
        append(if (messages.size == 1) "it was" else "they were")
        append(" not processed. Please send ")
        append(if (messages.size == 1) "it" else "them")
        append(" again:")
        messages.forEach { append("\n• ").append(describeHeld(it)) }
    }
}

/** "2 photos with “caption”", "“the start of a text…”", "1 file": what the pieces of one message held. */
private fun describeHeld(pieces: List<TelegramIncomingMessage>): String {
    fun count(n: Int, one: String, many: String) = if (n == 1) "1 $one" else "$n $many"
    val photos = pieces.sumOf { it.photoFileIds.size }
    val files = pieces.sumOf { it.attachments.size }
    val media = listOfNotNull(
        photos.takeIf { it > 0 }?.let { count(it, "photo", "photos") },
        files.takeIf { it > 0 }?.let { count(it, "file", "files") },
    ).joinToString(" and ")
    val text = pieces.map { it.text }.firstOrNull { it.isNotBlank() }?.let { raw ->
        val line = raw.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        "“" + (if (line.length > HELD_PREVIEW_CHARS) line.take(HELD_PREVIEW_CHARS).trimEnd() + "…" else line) + "”"
    }
    return listOfNotNull(media.ifEmpty { null }, text).joinToString(" with ").ifEmpty { "a message" }
}

/** How much of a dropped text its notice quotes. */
private const val HELD_PREVIEW_CHARS = 40

/**
 * Holds a sender's messages in one chat for a moment, so the pieces of one thing reach the agent as
 * one message: an album (Telegram sends one update per photo, the caption on one of them), a long
 * text the Telegram app split into several messages, a few forwards sent together. Telegram's own
 * pieces otherwise each started a turn, and all but the first were turned away as "busy". Only a
 * message with more pieces expected waits here ([expectsMorePieces]); a lone one never does. Each new
 * piece restarts the [quietMs] wait; a batch never waits longer than [maxWaitMs] from its first
 * piece ([albumMaxWaitMs] while it holds album pieces), nor grows past [maxItems]: a full batch goes
 * at once and the next piece starts a new one, even when a backlog offers many pieces in one go.
 * Batches are kept per chat AND sender, so nobody's words ever ride on someone else's message.
 */
internal class TelegramInboundBatcher(
    private val scope: CoroutineScope,
    private val quietMs: Long = INBOUND_QUIET_MS,
    private val maxWaitMs: Long = INBOUND_MAX_WAIT_MS,
    private val albumMaxWaitMs: Long = INBOUND_ALBUM_MAX_WAIT_MS,
    private val maxItems: Int = INBOUND_MAX_ITEMS,
    /**
     * Runs the merged message; [TelegramBotConfig] is the one the newest piece was judged against,
     * and the list is the pieces it was merged from.
     */
    private val dispatch: suspend (TelegramBotConfig, TelegramIncomingMessage, List<TelegramIncomingMessage>) -> Unit,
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

    /**
     * Drops the pieces waiting in [chatId] that came before update [beforeUpdateId] (/stop, /new, the
     * bot removed) and returns them, oldest first; none of them runs. A piece that came after it stays:
     * a backlog after a network gap can hold "/new" and then an album meant for the fresh chat.
     */
    fun drop(chatId: Long, beforeUpdateId: Long): List<TelegramIncomingMessage> = synchronized(batches) {
        val dropped = mutableListOf<TelegramIncomingMessage>()
        for (key in batches.keys.filter { it.first == chatId }) {
            val batch = batches.getValue(key)
            val (old, kept) = batch.items.partition { it.updateId < beforeUpdateId }
            dropped += old
            if (kept.isEmpty()) {
                batches.remove(key)
                batch.timer?.cancel()
            } else if (old.isNotEmpty()) {
                // The batch's own timer still sends what is left.
                batch.items.retainAll(kept)
            }
        }
        dropped.sortedBy { it.updateId }
    }

    /** Adds [m], judged against [cfg], to its sender's batch in its chat. */
    fun offer(cfg: TelegramBotConfig, m: TelegramIncomingMessage) {
        val key = m.chatId to m.senderId
        synchronized(batches) {
            val now = nowMs()
            val batch = batches.getOrPut(key) { Batch(now) }
            batch.items += m
            batch.cfg = cfg
            batch.timer?.cancel()
            if (batch.items.size >= maxItems) {
                // Full: it goes now and leaves the map, so the next piece starts a batch of its own. A
                // timer with no wait was not enough: a backlog offers every piece before any timer runs,
                // and each one cancelled the last one's and joined the same batch, past the cap.
                batches.remove(key)
                val items = batch.items.toList()
                scope.launch { dispatch(cfg, mergeIncoming(items), items) }
                return
            }
            val generation = ++batch.generation
            val cap = if (batch.items.any { it.mediaGroupId != null }) albumMaxWaitMs else maxWaitMs
            val wait = minOf(quietMs, cap - (now - batch.startedAtMs)).coerceAtLeast(0L)
            batch.timer = scope.launch {
                delay(wait)
                val (items, latestCfg) = synchronized(batches) {
                    // A newer piece restarted the wait (its own timer sends the batch).
                    if (batch.generation != generation || batches[key] !== batch) return@launch
                    batches.remove(key)
                    batch.items.toList() to batch.cfg
                }
                dispatch(latestCfg, mergeIncoming(items), items)
            }
        }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000
}

/**
 * The follow-ups of each chat waiting for its running turn: by coroutine, with the update each came
 * in, so a /stop or /new drops only what came before it ([takeBefore]). A chat whose last one is gone
 * leaves no entry behind (empty sets used to stay for every chat the bot ever queued in). Every
 * change of a chat's set runs under that chat's entry lock, so a mark never lands in a set an unmark
 * has just dropped.
 */
internal class PendingTurns {
    private val byChat = java.util.concurrent.ConcurrentHashMap<Long, Map<Job, Long>>()

    fun mark(chatId: Long, job: Job, updateId: Long) {
        byChat.compute(chatId) { _, waiting -> waiting.orEmpty() + (job to updateId) }
    }

    /**
     * Takes [job] off; false when it was no longer there ([takeBefore] took it for a /stop or /new,
     * which cancels it). Under the same entry lock as [takeBefore], so exactly one of them has it.
     */
    fun unmark(chatId: Long, job: Job?): Boolean {
        if (job == null) return false
        var had = false
        byChat.computeIfPresent(chatId) { _, waiting ->
            had = job in waiting
            (waiting - job).takeIf { it.isNotEmpty() }
        }
        return had
    }

    /** Takes off the jobs of [chatId] that came before update [beforeUpdateId] and returns them. */
    fun takeBefore(chatId: Long, beforeUpdateId: Long): List<Job> {
        var taken = emptyList<Job>()
        byChat.computeIfPresent(chatId) { _, waiting ->
            val (before, after) = waiting.entries.partition { it.value < beforeUpdateId }
            taken = before.map { it.key }
            after.associate { it.key to it.value }.takeIf { it.isNotEmpty() }
        }
        return taken
    }

    /** The chats with a message on its way. */
    fun chats(): Set<Long> = byChat.keys.toSet()
}
