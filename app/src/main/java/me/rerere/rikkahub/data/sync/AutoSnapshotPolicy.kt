package me.rerere.rikkahub.data.sync

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import me.rerere.common.android.Logging

/**
 * Pure rules for the automatic local quick snapshots: when one is due and which old
 * files to prune. Kept separate from the runner so the timing/retention logic is
 * unit-testable without Android.
 */
object AutoSnapshotPolicy {

    const val FILE_PREFIX = "auto_"

    /**
     * Taken by every restore just before it is published: the data that restore replaces.
     * Listed with the auto snapshots; the auto retention below never matches it.
     */
    const val PRE_RESTORE_PREFIX = "pre_restore_"
    const val PRE_RESTORE_KEEP = 3

    /** Every pre-restore copy younger than this stays, however many trial restores ran. */
    const val PRE_RESTORE_KEEP_DAYS = 7L

    /** Taken at boot before Room upgrades an older database (PreUpgradeSnapshot). */
    const val PRE_UPGRADE_PREFIX = "pre_upgrade_"

    private const val DAY_MS = 24L * 60 * 60 * 1000

    private val NAME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

    fun fileName(timestamp: LocalDateTime): String =
        FILE_PREFIX + timestamp.format(NAME_FORMAT) + ".zip"

    fun preRestoreFileName(timestamp: LocalDateTime): String =
        PRE_RESTORE_PREFIX + timestamp.format(NAME_FORMAT) + ".zip"

    /** The timestamp part of a snapshot name, for ordering both kinds together. */
    fun stampOf(name: String): String =
        name.removePrefix(FILE_PREFIX).removePrefix(PRE_RESTORE_PREFIX).removePrefix(PRE_UPGRADE_PREFIX)

    /**
     * True when a snapshot should run now. A zero [lastRunAtEpochMs] means "never ran"
     * and is immediately due; a missing/short interval falls back to the default.
     */
    fun isDue(
        enabled: Boolean,
        lastRunAtEpochMs: Long,
        nowEpochMs: Long,
        intervalDays: Int,
    ): Boolean {
        if (!enabled) return false
        if (lastRunAtEpochMs <= 0L) return true
        val days = intervalDays.coerceAtLeast(1)
        return nowEpochMs - lastRunAtEpochMs >= days * DAY_MS
    }

    /**
     * L10 10-BG-05 - delay until the next due time for the background snapshot scheduler;
     * null when scheduling should not happen (feature disabled). Zero means "due now".
     */
    fun scheduleDelayMs(
        enabled: Boolean,
        lastRunAtEpochMs: Long,
        nowEpochMs: Long,
        intervalDays: Int,
    ): Long? {
        if (!enabled) return null
        if (lastRunAtEpochMs <= 0L) return 0L
        val days = intervalDays.coerceAtLeast(1)
        val dueAt = lastRunAtEpochMs + days * DAY_MS
        return (dueAt - nowEpochMs).coerceAtLeast(0L)
    }

    /** S11: how long past its due time a snapshot waits for a charger before it runs anyway. */
    const val UNCHARGED_AFTER_MS = 48L * 60 * 60 * 1000

    /**
     * S11: the delay until the snapshot runs without a charger: [UNCHARGED_AFTER_MS] past its due
     * time (a first snapshot: that long from now); zero when already that late, null when the
     * feature is off.
     */
    fun unchargedDelayMs(
        enabled: Boolean,
        lastRunAtEpochMs: Long,
        nowEpochMs: Long,
        intervalDays: Int,
    ): Long? {
        if (!enabled) return null
        if (lastRunAtEpochMs <= 0L) return UNCHARGED_AFTER_MS
        val dueAt = lastRunAtEpochMs + intervalDays.coerceAtLeast(1) * DAY_MS
        return (dueAt + UNCHARGED_AFTER_MS - nowEpochMs).coerceAtLeast(0L)
    }

    /**
     * True when a new snapshot is under half the size of the newest earlier one (of at least
     * 1 MB): more likely lost data than a cleanup, so nothing older is pruned this time.
     */
    fun shrankSharply(previousBytes: Long?, newBytes: Long): Boolean =
        previousBytes != null && previousBytes >= 1_000_000L && newBytes * 2 < previousBytes

    /**
     * The auto snapshots to prune after [written] was added to [existing] (which includes it).
     * Normally the newest [keep] stay. When [written] is under half the size of the largest
     * earlier snapshot ([shrankSharply]), every full-size snapshot stays and only the small
     * ones rotate: comparing with the largest, not the newest, keeps the guard on for every
     * run after a loss instead of only the first.
     */
    fun selectForPruning(existing: List<File>, written: File, keep: Int): List<File> {
        val largestBefore = existing
            .filter { it.isFile && it.name.startsWith(FILE_PREFIX) && it.name != written.name }
            .maxOfOrNull { it.length() }
        val pool = if (shrankSharply(largestBefore, written.length())) {
            existing.filter { it.isFile && shrankSharply(largestBefore, it.length()) }
        } else {
            existing
        }
        return selectForDeletion(pool, keep).filter { it.name != written.name }
    }

    /**
     * Pre-restore copies to delete: past the newest [keep] AND older than [keepDays], so a few
     * trial restores can never push out the copy of his real data. A name whose time cannot be
     * read is kept.
     */
    fun preRestoreToDelete(
        existing: List<File>,
        now: LocalDateTime,
        keep: Int = PRE_RESTORE_KEEP,
        keepDays: Long = PRE_RESTORE_KEEP_DAYS,
    ): List<File> {
        val cutoff = now.minusDays(keepDays)
        return selectForDeletion(existing, keep, PRE_RESTORE_PREFIX).filter { f ->
            runCatching { LocalDateTime.parse(stampOf(f.name).removeSuffix(".zip"), NAME_FORMAT) }
                .onFailure { Logging.log("AutoSnapshotPolicy", "${f.name} has no readable date; kept: ${it.message}") }
                .getOrNull()?.isBefore(cutoff) == true
        }
    }

    /**
     * Files to delete so that at most [keep] snapshots named with [prefix] remain.
     * Timestamped names sort chronologically, so the newest [keep] are kept and every
     * non-matching file is ignored. [keep] is floored at 1 - never delete everything.
     */
    fun selectForDeletion(existing: List<File>, keep: Int, prefix: String = FILE_PREFIX): List<File> {
        val snapshots = existing
            .filter { it.isFile && it.name.startsWith(prefix) }
            .sortedByDescending { it.name }
        return snapshots.drop(keep.coerceAtLeast(1))
    }
}
