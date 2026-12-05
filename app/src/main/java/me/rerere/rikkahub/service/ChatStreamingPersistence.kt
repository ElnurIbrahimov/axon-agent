package me.rerere.rikkahub.service

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.model.Conversation

private const val TAG = "ChatStreamingPersistence"

/** Persist a stream snapshot at most twice per second while keeping the collector ordered. */
private const val STREAMING_PERSIST_INTERVAL_MS = 500L

/**
 * 2026-10-03 perf round - streaming persistence extracted from ChatService (slice 1).
 *
 * Streaming chunks can arrive once per token. Persisting every chunk rewrites all message
 * nodes and can throttle the provider, while persisting only at the end loses the visible
 * response when the user changes screens or the process is killed. Keep the durable
 * snapshot reasonably fresh without turning Room into the stream's bottleneck.
 *
 * Owns the dirty-marker bookkeeping and flush policy for the twice-per-second stream
 * snapshots. The Room write itself ([persistSnapshot]) and the per-conversation mutex
 * map deliberately stay with ChatService: the same mutex serializes explicit saves
 * (approvals, edits, titles) against stream flushes, so splitting it across two
 * owners would break that ordering guarantee. This class keeps only what is
 * streaming-specific: sequence markers, last-persist timestamps, flush/forget lifecycle.
 *
 * With a [writerScope], [mark] only signals: a writer of its own (on [writerContext]) saves each
 * marked chat at most every [STREAMING_PERSIST_INTERVAL_MS], the first mark at once and the last
 * one after the stream pauses. The stream collector used to run that save inline, so no chunk
 * reached the screen while the Room transaction re-encoded the reply (twice a second). Explicit
 * [persistNow] calls (the tool breadcrumb, the final save at completion) still save on the
 * caller and are awaited.
 */
class ChatStreamingPersistence(
    private val mutexFor: (Uuid) -> Mutex,
    private val conversationValue: (Uuid) -> Conversation,
    private val generatingSessionIds: () -> Set<Uuid>,
    private val persistSnapshot: suspend (
        conversationId: Uuid,
        conversation: Conversation,
        updateSearchIndex: Boolean,
    ) -> Boolean,
    /** Monotonic ms; the writer's waits are measured on it. Tests pass virtual time. */
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    /** Where the background writer runs. Null: [mark] only marks (saves happen on persistNow/flush). */
    private val writerScope: CoroutineScope? = null,
    private val writerContext: CoroutineContext = EmptyCoroutineContext,
) {
    /**
     * A monotonically increasing marker lets a flush tell whether a newer stream chunk arrived
     * while the Room transaction was in progress. Removing only the marker we observed avoids
     * dropping that newer dirty state.
     */
    private val sequence = AtomicLong(0L)
    private val pending = ConcurrentHashMap<Uuid, Long>()
    private val lastPersistAt = ConcurrentHashMap<Uuid, Long>()

    /** Chats the writer should save; a mark during a save queues the chat again. */
    private val queued: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /** The writer's own attempts, so a save that keeps failing is not retried in a loop. */
    private val lastAttemptAt = ConcurrentHashMap<Uuid, Long>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val writerStarted = AtomicBoolean(false)

    /** Marks [conversationId] dirty. Never suspends; with a writer, the save follows off the caller. */
    fun mark(conversationId: Uuid) {
        pending[conversationId] = sequence.incrementAndGet()
        val scope = writerScope ?: return
        queued += conversationId
        if (writerStarted.compareAndSet(false, true)) {
            scope.launch(writerContext) { runWriter() }
        }
        wake.trySend(Unit)
    }

    /**
     * Persist the newest in-memory state. The snapshot is read while the persistence mutex is
     * held, so a user edit/approval racing with a stream flush cannot be overwritten by an older
     * chunk. A failed write leaves the dirty marker in place for the next chunk or lifecycle flush.
     *
     * [settled]: the reply is no longer being written, though its job still runs (the save after
     * Continue, a resume or a long-task round), so it is saved without the "interrupted" mark.
     */
    suspend fun persistNow(
        conversationId: Uuid,
        updateSearchIndex: Boolean = false,
        settled: Boolean = false,
    ) {
        val observedMarker = pending[conversationId] ?: return
        write(conversationId, updateSearchIndex, observedMarker, settled)
    }

    /**
     * [observedMarker] null is the writer's save: it reads the marker under the lock and skips
     * when there is none, so a save that ran first (the final one at completion) is never
     * followed by an older "still writing" copy.
     */
    private suspend fun write(conversationId: Uuid, updateSearchIndex: Boolean, observedMarker: Long?, settled: Boolean = false) {
        var marker = observedMarker
        val persisted = runCatching {
            mutexFor(conversationId).withLock {
                if (marker == null) marker = pending[conversationId]
                val observed = marker
                if (observed == null) {
                    false
                } else {
                    val live = conversationValue(conversationId)
                    // While the reply is being written its saved copy says "interrupted"; the save
                    // when it ends writes the real outcome. A copy the app was closed on keeps the mark.
                    val snapshot = if (!settled && conversationId in generatingSessionIds()) live.withInterruptedMark() else live
                    persistSnapshot(conversationId, snapshot, updateSearchIndex).also { saved ->
                        // Cleared under the lock (keeping a marker that arrived while the transaction
                        // ran): a writer waiting for the lock must not find it and save an older
                        // "still writing" copy over this one.
                        if (saved) pending.remove(conversationId, observed)
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "persistStreamingStateNow failed for $conversationId", it)
        }.getOrDefault(false)

        if (persisted && marker != null) lastPersistAt[conversationId] = clock()
    }

    private suspend fun runWriter() {
        while (true) {
            wake.receive()
            while (queued.isNotEmpty()) {
                val now = clock()
                var waitMs = Long.MAX_VALUE
                for (conversationId in queued.toList()) {
                    val sinceSave = now - lastSaveAt(conversationId)
                    if (sinceSave >= STREAMING_PERSIST_INTERVAL_MS) {
                        queued.remove(conversationId)
                        lastAttemptAt[conversationId] = now
                        write(conversationId, updateSearchIndex = false, observedMarker = null)
                    } else {
                        waitMs = minOf(waitMs, STREAMING_PERSIST_INTERVAL_MS - sinceSave)
                    }
                }
                if (waitMs != Long.MAX_VALUE) delay(waitMs)
            }
        }
    }

    private fun lastSaveAt(conversationId: Uuid): Long =
        maxOf(lastPersistAt[conversationId] ?: NEVER, lastAttemptAt[conversationId] ?: NEVER)

    suspend fun flush() {
        val ids = buildSet {
            addAll(pending.keys)
            addAll(generatingSessionIds())
        }
        ids.forEach { persistNow(it) }
    }

    /** Drop bookkeeping for every conversation (shutdown/cleanup). */
    fun clearAll() {
        pending.clear()
        lastPersistAt.clear()
        queued.clear()
        lastAttemptAt.clear()
    }

    /**
     * Forget [conversationId]'s streaming state if no dirty marker is pending.
     * @return true when it was idle (caller may then also evict the shared mutex).
     */
    fun forgetIfIdle(conversationId: Uuid): Boolean {
        if (!pending.containsKey(conversationId)) {
            lastPersistAt.remove(conversationId)
            lastAttemptAt.remove(conversationId)
            return true
        }
        return false
    }

    /** Unconditional forget (session dropped / conversation deleted). */
    fun forget(conversationId: Uuid) {
        pending.remove(conversationId)
        lastPersistAt.remove(conversationId)
        queued.remove(conversationId)
        lastAttemptAt.remove(conversationId)
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE / 2
    }
}

/**
 * Every reply still being written, marked "interrupted" when it has no mark yet: the last reply,
 * and in a room every member reply of this round that has not finished (several are written at
 * once). Only the last one used to be marked, so after the app was killed mid-round the other
 * half-written replies read as finished answers and offered no Continue.
 */
internal fun Conversation.withInterruptedMark(): Conversation {
    if (messageNodes.isEmpty()) return this
    val roundStart = messageNodes.indexOfLast { it.currentMessage.role == me.rerere.ai.core.MessageRole.USER } + 1
    var changed = false
    val nodes = messageNodes.mapIndexed { index, node ->
        val reply = node.currentMessage
        val unfinished = reply.role == me.rerere.ai.core.MessageRole.ASSISTANT && reply.stopReason == null &&
            (index == messageNodes.lastIndex || (index >= roundStart && reply.finishedAt == null))
        if (!unfinished) {
            node
        } else {
            changed = true
            node.copy(messages = node.messages.map { if (it.id == reply.id) it.copy(stopReason = "interrupted") else it })
        }
    }
    return if (changed) copy(messageNodes = nodes) else this
}
