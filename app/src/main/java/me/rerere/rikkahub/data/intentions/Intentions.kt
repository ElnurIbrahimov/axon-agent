package me.rerere.rikkahub.data.intentions

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.dao.IntentionCueDao
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import me.rerere.rikkahub.workflow.trigger.AppForegroundDispatcher

private const val TAG = "Intentions"

/** Mentions closer together than this count as one encounter. */
internal const val EXPOSURE_SPACING_MS = 60L * 60 * 1000

/** At most this many topic lines go into one turn. */
private const val MAX_TOPIC_LINES = 3

/** OS-side registrations for the armed cues (Wi-Fi + charging work, place geofences). */
interface CueRegistrar {
    /**
     * Brings the registrations in line with [rows] (every cue row, any state). Returns, for armed
     * rows, whether the phone can watch for the cue; rows left out keep their current flag.
     */
    suspend fun sync(rows: List<IntentionCueEntity>): Map<String, Boolean>

    companion object {
        val NONE: CueRegistrar = object : CueRegistrar {
            override suspend fun sync(rows: List<IntentionCueEntity>): Map<String, Boolean> = emptyMap()
        }
    }
}

/** The armed cues, read without the database by the hot paths (listener, accessibility). */
internal class CueSnapshot(
    /** Draft, armed and fired rows: the ones a mention can stamp. */
    val live: List<IntentionCueEntity>,
    val armed: List<Pair<IntentionCueEntity, CueSpec>>,
) {
    val person = armed.filter { it.second.type == CueTypes.PERSON }
    val app = armed.filter { it.second.type == CueTypes.APP }
    val topic = armed.filter { it.second.type == CueTypes.TOPIC }
}

/**
 * Process-wide pointer to the last snapshot, so the notification listener and the accessibility
 * hook can match without touching the database (null until the first load in this process).
 */
internal object IntentionCueRegistry {
    @Volatile var snapshot: CueSnapshot? = null
        private set

    fun publish(next: CueSnapshot) {
        snapshot = next
        // App cues keep the foreground tracking on only while one is armed.
        AppForegroundDispatcher.setIntentionAppCueCount(next.app.size)
    }
}

/**
 * Cue-fired intentions (memory plan 2): a commitment plus one `intention_cue` row. Every write
 * goes through here and refreshes the in-memory snapshot the cue sources match against; after a
 * process death the snapshot loads lazily (and at app start through [resume]).
 */
class Intentions(
    private val dao: IntentionCueDao,
    private val commitments: CommitmentStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val registrar: CueRegistrar = CueRegistrar.NONE,
) {
    private val lock = Mutex()
    private val version = MutableStateFlow(0L)

    @Volatile private var cache: CueSnapshot? = null

    /** Every cue row, re-read after each change made through this class. */
    val cuesFlow: Flow<List<IntentionCueEntity>> = version.map { dao.all() }

    /**
     * Gives [commitmentId] a cue, replacing any earlier one. [armed] false leaves it a draft (an
     * implicit cue waits for his Arm). Attach after the commitment row exists: a cue whose
     * commitment is not open or snoozed is retired as done.
     */
    suspend fun attach(commitmentId: String, spec: CueSpec, origin: String, armed: Boolean) {
        require(spec.type in CueTypes.ALL) { "unknown cue type ${spec.type}" }
        lock.withLock {
            val now = clock()
            val earlier = dao.get(commitmentId)
            dao.upsert(
                IntentionCueEntity(
                    commitmentId = commitmentId,
                    cueType = spec.type,
                    cueJson = CueSpecs.encode(spec),
                    state = if (armed) CueStates.ARMED else CueStates.DRAFT,
                    origin = origin,
                    armedAt = if (armed) now else null,
                    lastExposureAt = earlier?.lastExposureAt,
                    exposures = earlier?.exposures ?: 0,
                    createdAt = earlier?.createdAt ?: now,
                    updatedAt = now,
                ),
            )
            // A cue of another type leaves its old registration (work, geofence) behind otherwise.
            val replaced = earlier?.takeIf { it.cueType != spec.type }?.copy(state = CueStates.CANCELLED, updatedAt = now)
            reloadWithRetired()
            syncLocked(retired = listOfNotNull(replaced))
        }
    }

    suspend fun arm(commitmentId: String) {
        transition(commitmentId, CueEvent.Arm)
    }

    /**
     * His answer (or the commitment's fate). Done also closes the commitment; "not now" counts as
     * having been reminded.
     */
    suspend fun answer(commitmentId: String, event: CueEvent) {
        transition(commitmentId, event)
        if (event is CueEvent.Done) {
            // Outside the lock: setStatus answers this cue again (CommitmentClosed), a no-op by now.
            commitments.setStatus(commitmentId, CommitmentStatus.DONE, clock())
        }
    }

    /** Drops the cue (the commitment stays). */
    suspend fun remove(commitmentId: String) {
        lock.withLock {
            val gone = dao.get(commitmentId) ?: return
            dao.delete(commitmentId)
            reloadWithRetired()
            // Handed over as cancelled so its work and geofence go too.
            syncLocked(retired = listOf(gone.copy(state = CueStates.CANCELLED, updatedAt = clock())))
        }
    }

    suspend fun cue(commitmentId: String): IntentionCueEntity? = dao.get(commitmentId)

    /** The armed cues with their specs: from memory, loading once after a process start. */
    suspend fun armedSnapshot(): List<Pair<IntentionCueEntity, CueSpec>> = snapshot().armed

    /**
     * He met the intention (shown on Today or Commitments, a nudge he answered, a mention in chat).
     * Encounters within an hour of the last one count once; no OS registration changes.
     */
    suspend fun noteExposure(commitmentId: String) {
        lock.withLock {
            val row = dao.get(commitmentId) ?: return
            val stamped = stampExposure(row, clock()) ?: return
            dao.upsert(stamped)
            reloadLocked()
        }
    }

    /**
     * Re-reads every cue, retires those whose commitment closed or that expired, and re-registers
     * the OS side (place geofences do not survive a reboot). Run at app start.
     */
    suspend fun resume() {
        lock.withLock { reloadAndSyncLocked() }
    }

    /**
     * Applies [event]; returns the new row, or null when nothing changed (another path got there
     * first, or the event does not apply). The cue sources fire through this.
     */
    internal suspend fun transition(commitmentId: String, event: CueEvent): IntentionCueEntity? = lock.withLock {
        val row = dao.get(commitmentId) ?: return@withLock null
        val now = clock()
        var next = IntentionLifecycle.next(row, event, now)
        if (event is CueEvent.NotNow && next != row) next = stampExposure(next, now) ?: next
        if (next == row) return@withLock null
        dao.upsert(next)
        reloadAndSyncLocked()
        next
    }

    /** The commitment behind a cue while it is open or snoozed; null once closed or deleted. */
    internal suspend fun activeCommitment(commitmentId: String): CommitmentEntity? =
        commitments.allFlow.first().firstOrNull { it.id == commitmentId && it.isActive() }

    /**
     * His message in an interactive chat: armed topic cues it touches give the volatile line
     * "Open intention on this topic: ..."; an open intention it mentions counts as seen.
     * Returns null when there is nothing to add. Reads the database only when a cue is live.
     */
    internal suspend fun onOwnerMessage(message: String): String? {
        val snap = snapshot()
        if (snap.live.isEmpty() || message.isBlank()) return null
        val words = CueText.tokens(message)
        val topicIds = snap.topic.filter { (_, spec) ->
            spec.keywords.any { keyword -> CueText.containsStem(words, CueText.tokens(keyword)) }
        }.map { it.first.commitmentId }
        val open = commitments.allFlow.first().filter { it.isActive() }.associateBy { it.id }
        val mentioned = snap.live.filter { row ->
            open[row.commitmentId]?.let { CueText.mentions(message, it.text) } == true
        }
        if (mentioned.isNotEmpty()) {
            lock.withLock {
                var changed = false
                for (row in mentioned) {
                    val current = dao.get(row.commitmentId) ?: continue
                    val stamped = stampExposure(current, clock()) ?: continue
                    dao.upsert(stamped)
                    changed = true
                }
                if (changed) reloadLocked()
            }
        }
        val lines = topicIds.mapNotNull { id -> open[id]?.text?.let { "Open intention on this topic: $it" } }
            .take(MAX_TOPIC_LINES)
        return lines.joinToString("\n").ifEmpty { null }
    }

    private suspend fun snapshot(): CueSnapshot = cache ?: lock.withLock { cache ?: reloadLocked() }

    private fun stampExposure(row: IntentionCueEntity, now: Long): IntentionCueEntity? {
        if (row.state in CueStates.TERMINAL) return null
        val last = row.lastExposureAt
        if (last != null && now - last < EXPOSURE_SPACING_MS) return null
        return row.copy(lastExposureAt = now, exposures = row.exposures + 1, updatedAt = now)
    }

    /** Reload; a cue retired on the way also updates the OS registrations. */
    private suspend fun reloadLocked(): CueSnapshot {
        val (snap, retired) = reloadWithRetired()
        return if (retired) syncLocked() else snap
    }

    /** Reload, then bring the OS registrations and the "unavailable" flags in line. */
    private suspend fun reloadAndSyncLocked(): CueSnapshot {
        reloadWithRetired()
        return syncLocked()
    }

    /**
     * Reads every row, retires cues whose commitment is gone or closed and cues past expires_at,
     * and publishes the snapshot. The flag tells whether a state changed.
     */
    private suspend fun reloadWithRetired(): Pair<CueSnapshot, Boolean> {
        val now = clock()
        val rows = dao.all()
        val active = if (rows.any { it.state !in CueStates.TERMINAL }) {
            commitments.allFlow.first().filter { it.isActive() }.mapTo(HashSet()) { it.id }
        } else {
            emptySet()
        }
        var retired = false
        val current = rows.map { row ->
            if (row.state in CueStates.TERMINAL) return@map row
            val event = when {
                row.commitmentId !in active -> CueEvent.CommitmentClosed
                row.expiresAt != null && now >= row.expiresAt -> CueEvent.Expire
                else -> null
            } ?: return@map row
            val next = IntentionLifecycle.next(row, event, now)
            if (next != row) {
                dao.upsert(next)
                retired = true
            }
            next
        }
        val armed = current.filter { it.state == CueStates.ARMED }
            .mapNotNull { row -> row.spec()?.let { row to it } }
        val snap = CueSnapshot(live = current.filter { it.state !in CueStates.TERMINAL }, armed = armed)
        cache = snap
        IntentionCueRegistry.publish(snap)
        version.value = version.value + 1
        return snap to retired
    }

    /**
     * Registers the current rows with the OS and stores the "unavailable" flags it reports.
     * [retired] are rows no longer in the table (removed or replaced) whose registrations must go.
     */
    private suspend fun syncLocked(retired: List<IntentionCueEntity> = emptyList()): CueSnapshot {
        val rows = dao.all()
        val availability = try {
            registrar.sync(rows + retired)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cue registrations not brought in line", e)
            emptyMap()
        }
        var changed = false
        for (row in rows) {
            val available = availability[row.commitmentId] ?: continue
            if (row.unavailable == !available) continue
            val meta = IntentionMeta.with(
                row.metaJson,
                IntentionMeta.UNAVAILABLE,
                if (available) null else JsonPrimitive(true),
            )
            dao.upsert(row.copy(metaJson = meta, updatedAt = clock()))
            changed = true
        }
        val current = cache
        return if (changed || current == null) reloadWithRetired().first else current
    }

    private fun CommitmentEntity.isActive() =
        status == CommitmentStatus.OPEN || status == CommitmentStatus.SNOOZED
}
