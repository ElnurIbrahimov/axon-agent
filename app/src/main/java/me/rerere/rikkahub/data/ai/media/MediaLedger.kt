package me.rerere.rikkahub.data.ai.media

import me.rerere.rikkahub.data.db.dao.MediaLedgerDao
import me.rerere.rikkahub.data.db.entity.MediaLedgerEntity
import android.util.Log
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** His daily cap for a kind of paid media ("image", "video", "music"): null = no limit, 0 = none allowed. */
fun interface MediaCaps {
    suspend fun dailyCap(kind: String): Int?
}

/** A paid call's place in the day's ledger, taken before it spends. */
sealed interface MediaHold {
    /** Past his daily cap: the call doesn't run. */
    data class Refused(val reason: String) : MediaHold

    /** The call may run; [rowId] is its reserved row, null when the ledger couldn't be written (it runs unrecorded). */
    data class Held(val rowId: Long?, val kind: String) : MediaHold
}

/**
 * Paid media he can see and cap. Every paid image, video or song the assistant makes is a row in
 * the v65 media_ledger table, by local day; the approval card says which one this is today ("3rd
 * paid video today"), and an optional daily cap per kind refuses the next call before it spends.
 * The cap is checked and the row reserved in one step under one lock ([hold]), so two calls at
 * once can't both pass; the row becomes what the call made, or goes, afterwards ([settle]).
 * The ledger is bookkeeping: if it can't be written, the call still runs and its result stands.
 * Counts only, no prices: prices go stale. (MediaSpendLedger keeps the per-chat session counts.)
 */
/** How many days of paid media calls the ledger keeps (the daily caps need today's only). */
internal const val MEDIA_LEDGER_KEEP_DAYS = 90L

/** Drops ledger rows older than [MEDIA_LEDGER_KEEP_DAYS] before [today]; the rows deleted. */
internal suspend fun pruneMediaLedger(dao: MediaLedgerDao, today: java.time.LocalDate = java.time.LocalDate.now()): Int =
    dao.pruneBefore(today.minusDays(MEDIA_LEDGER_KEEP_DAYS).toString())

class MediaLedger(
    private val dao: MediaLedgerDao,
    private val caps: MediaCaps,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()

    private fun today(): String = Instant.ofEpochMilli(now()).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    /**
     * Checks his cap for [n] more of [kind] and, when they fit, reserves them (a row written now,
     * before anything is spent).
     */
    suspend fun hold(conversationId: String?, kind: String, n: Int): MediaHold = lock.withLock {
        val ledgerKind = ledgerKind(kind)
        val id = try {
            capRefusal(ledgerKind, n)?.let { return@withLock MediaHold.Refused(it) }
            // Not cancelled half-way: a row that commits keeps its id, and a stop is seen just
            // below (refresh), where the row is deleted.
            withContext(NonCancellable) {
                dao.insert(
                    MediaLedgerEntity(
                        conversationId = conversationId,
                        kind = ledgerKind,
                        service = "",
                        count = n,
                        day = today(),
                        atMs = now(),
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "media ledger unavailable; the $ledgerKind call runs unrecorded", e)
            return@withLock MediaHold.Held(null, ledgerKind)
        }
        // Once the row is in, its id is kept: settle gives it back if the call makes nothing.
        try {
            refresh(ledgerKind)
        } catch (e: CancellationException) {
            // Stopped before the call could run: the reserved row goes, so it never counts.
            withContext(NonCancellable) {
                try {
                    dao.delete(id)
                } catch (gone: Exception) {
                    Log.w(TAG, "media ledger: dropping the stopped $ledgerKind reservation failed", gone)
                }
            }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "media ledger: reading today's $ledgerKind count failed; the reservation stands", e)
        }
        MediaHold.Held(id, ledgerKind)
    }

    /**
     * After the call: its reservation becomes the [produced] outputs of [service], or is given back
     * when it made none. Never throws and isn't cancelled half-way: bookkeeping can't fail a paid call.
     */
    suspend fun settle(hold: MediaHold.Held, produced: Int, service: String) {
        val id = hold.rowId ?: return
        withContext(NonCancellable) {
            try {
                lock.withLock {
                    if (produced <= 0) dao.delete(id) else dao.settle(id, produced, service)
                    refresh(hold.kind)
                }
            } catch (e: Exception) {
                Log.w(TAG, "media ledger: settling the ${hold.kind} call failed", e)
            }
        }
    }

    /** How many paid outputs of [kind] were made (or are reserved) today. */
    suspend fun todayCount(kind: String): Int = dao.countFor(ledgerKind(kind), today())

    /** Why [n] more of [kind] would go past his daily cap, in words for him; null when they fit or there's no cap. */
    suspend fun capRefusal(kind: String, n: Int = 1): String? {
        val ledgerKind = ledgerKind(kind)
        val cap = caps.dailyCap(ledgerKind)?.takeIf { it >= 0 } ?: return null
        val used = todayCount(ledgerKind)
        if (used + n <= cap) return null
        return "Daily cap reached: you allow ${amount(cap, ledgerKind)} a day and ${amount(used, ledgerKind)} " +
            "${if (used == 1) "was" else "were"} made today. Raise the cap in Settings -> Video generation, or wait until tomorrow."
    }

    /** Reads today's counts in the background (at start), so the approval card knows them. */
    fun startRefresh(scope: kotlinx.coroutines.CoroutineScope) {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { refresh() }
    }

    /** Reads today's counts again, for the approval card. */
    suspend fun refresh(kind: String? = null) {
        val day = today()
        (kind?.let { listOf(ledgerKind(it)) } ?: KINDS).forEach { k -> todayCounts[k] = day to dao.countFor(k, day) }
    }

    companion object {
        private const val TAG = "MediaLedger"

        val KINDS = listOf("image", "video", "music")

        /** An edit is a paid image too. */
        fun ledgerKind(kind: String): String = if (kind == "edit") "image" else kind

        /** The last counts read, by kind: (day, count). Read by the approval card, which can't wait on the database. */
        private val todayCounts = ConcurrentHashMap<String, Pair<String, Int>>()

        /** The kind of paid media a tool makes, or null for any other tool. */
        fun kindOfTool(toolName: String): String? = when (toolName) {
            "generate_image", "edit_image" -> "image"
            "generate_video" -> "video"
            "generate_music" -> "music"
            else -> null
        }

        /**
         * "3rd paid video today": which paid output of its kind the call about to be approved is,
         * from the last count read (none read yet, or another day: the 1st).
         */
        fun approvalNote(toolName: String, today: LocalDate = LocalDate.now()): String? {
            val kind = kindOfTool(toolName) ?: return null
            val (day, count) = todayCounts[kind] ?: (today.toString() to 0)
            val next = (if (day == today.toString()) count else 0) + 1
            return "${ordinal(next)} paid ${noun(kind, 1)} today"
        }

        internal fun ordinal(n: Int): String {
            val suffix = when {
                n % 100 in 11..13 -> "th"
                n % 10 == 1 -> "st"
                n % 10 == 2 -> "nd"
                n % 10 == 3 -> "rd"
                else -> "th"
            }
            return "$n$suffix"
        }

        private fun noun(kind: String, n: Int): String = when (kind) {
            "image" -> if (n == 1) "image" else "images"
            "video" -> if (n == 1) "video" else "videos"
            else -> if (n == 1) "song" else "songs"
        }

        private fun amount(n: Int, kind: String) = "$n ${noun(kind, n)}"
    }
}

/** What a paid call made, filled in when it succeeds; [made] stays 0 when it fails. */
class PaidOutput {
    var made: Int = 0
        private set
    var service: String = ""
        private set

    fun made(n: Int, by: String) {
        made = n
        service = by
    }
}

/** Settles [hold] with what [paid] made (after the call, whatever happened). Never throws. */
suspend fun MediaLedger?.settle(hold: MediaHold?, paid: PaidOutput) {
    if (this != null && hold is MediaHold.Held) settle(hold, paid.made, paid.service)
}
