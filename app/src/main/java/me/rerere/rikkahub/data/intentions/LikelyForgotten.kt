package me.rerere.rikkahub.data.intentions

import java.time.Instant
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity

/**
 * "Remind only when he is likely to have forgotten" (memory plan 2), pure.
 *
 * p_remember = exp(-dt / S), with S = 1 day x 2^(exposures - 1), at most 30 days; dt runs from the
 * last time he met the intention (a mention in chat, its row opened on the Commitments page, a nudge he
 * answered) or, failing that, from when it was armed. A cue that matches is:
 * - silent while he mentioned it in the last 12 h, or while p >= 0.5;
 * - otherwise a reminder, moved to 08:00 when it falls between 22:00 and 08:00.
 * The first fire of a cue he asked for himself (explicit, through the tool, or an extracted one he
 * armed) skips the forgetting test: that reminder is the one he requested. Commitments carry no importance, so
 * the "due within 24 h at importance 3" rule has nothing to read and is left out.
 */
object LikelyForgotten {
    const val DAY_MS = 24L * 60 * 60 * 1000
    const val MAX_STRENGTH_MS = 30 * DAY_MS
    const val MENTION_SILENCE_MS = 12L * 60 * 60 * 1000
    const val REMIND_BELOW = 0.5
    const val NIGHT_FROM_HOUR = 22
    const val MORNING_HOUR = 8

    sealed interface Decision {
        data object Remind : Decision
        /** He likely still has it in mind; reminding makes sense from [untilMs]. */
        data class Silent(val untilMs: Long) : Decision
        /** A reminder, held until the morning. */
        data class Defer(val untilMs: Long) : Decision
    }

    /** S: how long the intention stays in mind after [exposures] encounters. */
    fun strengthMs(exposures: Int): Long {
        val doublings = (exposures - 1).coerceIn(-1, 30)
        return minOf((DAY_MS * 2.0.pow(doublings)).toLong(), MAX_STRENGTH_MS)
    }

    fun pRemember(sinceMs: Long, nowMs: Long, exposures: Int): Double {
        val dt = (nowMs - sinceMs).coerceAtLeast(0L)
        return exp(-dt.toDouble() / strengthMs(exposures))
    }

    fun decide(row: IntentionCueEntity, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Decision {
        // An extracted (implicit) cue is only ever armed by his Arm tap, so an armed one is his ask too.
        val ownerAsked = row.origin == CueOrigins.EXPLICIT || row.origin == CueOrigins.TOOL ||
            (row.origin == CueOrigins.IMPLICIT && row.armedAt != null)
        if (!(ownerAsked && row.fireCount == 0)) {
            val lastMention = row.lastExposureAt
            if (lastMention != null && nowMs - lastMention < MENTION_SILENCE_MS) {
                return Decision.Silent(maxOf(lastMention + MENTION_SILENCE_MS, forgottenAt(row)))
            }
            val since = sinceOf(row)
            if (pRemember(since, nowMs, row.exposures) >= REMIND_BELOW) {
                return Decision.Silent(forgottenAt(row))
            }
        }
        val morning = morningAfterNight(nowMs, zone) ?: return Decision.Remind
        return Decision.Defer(morning)
    }

    /** The next 08:00 when [nowMs] falls in 22:00-08:00 local time; null in the day. */
    fun morningAfterNight(nowMs: Long, zone: ZoneId): Long? {
        val local = Instant.ofEpochMilli(nowMs).atZone(zone)
        val hour = local.hour
        if (hour in MORNING_HOUR until NIGHT_FROM_HOUR) return null
        val day = if (hour >= NIGHT_FROM_HOUR) local.toLocalDate().plusDays(1) else local.toLocalDate()
        return day.atTime(MORNING_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
    }

    private fun sinceOf(row: IntentionCueEntity): Long =
        maxOf(row.lastExposureAt ?: 0L, row.armedAt ?: 0L, row.createdAt)

    /** When p drops below 0.5: since + S x ln 2. */
    private fun forgottenAt(row: IntentionCueEntity): Long =
        sinceOf(row) + ceil(strengthMs(row.exposures) * ln(1.0 / REMIND_BELOW)).toLong()
}
