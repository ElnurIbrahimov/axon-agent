package me.rerere.rikkahub.data.phone

import java.time.LocalDate
import java.time.ZoneId
import me.rerere.rikkahub.data.db.dao.PhoneLogDao

/**
 * The day logs keep 90 days: app usage, place visits and coverage older than that are deleted,
 * and so are places he never named and has not been to in that time. Places he named stay.
 */
object PhoneLogRetention {
    const val KEEP_DAYS = 90L

    /** Keeps [today] and the 89 days before it; returns how many rows went. */
    suspend fun prune(dao: PhoneLogDao, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Int {
        val oldestKept = today.minusDays(KEEP_DAYS - 1)
        val cutoff = oldestKept.toString()
        return dao.deleteUsageBefore(cutoff) +
            dao.deleteVisitsBefore(cutoff) +
            dao.deleteCoverageBefore(cutoff) +
            dao.deleteStalePlaces(PhoneDays.startMs(oldestKept, zone))
    }
}
