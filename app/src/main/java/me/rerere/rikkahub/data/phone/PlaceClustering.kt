package me.rerere.rikkahub.data.phone

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity

/** One location fix as it arrives. It is folded into the candidate and never stored. */
data class PlaceFix(val lat: Double, val lng: Double, val accuracyM: Float, val atMs: Long)

/** The only place state kept between fixes: where he seems to be, since when, and how many fixes agreed. */
data class PlaceCandidate(val lat: Double, val lng: Double, val firstAt: Long, val lastAt: Long, val fixes: Int)

/** A stay that ended and lasted long enough to count as a visit. */
data class ClosedStay(val lat: Double, val lng: Double, val arrivedAt: Long, val leftAt: Long)

/** What one fix did: the candidate to keep (null = none) and the visit it closed, if any. */
data class ClusterStep(val candidate: PlaceCandidate?, val closed: ClosedStay?)

/** A label for a visit; [persist] is false for the "Place near" fallback, so a later visit can still geocode. */
data class PlaceLabel(val text: String, val persist: Boolean)

/** One local day's share of a stay. */
data class DayPart(val day: String, val startMs: Long, val endMs: Long)

/**
 * Dwell clustering for the places log, pure so it can be tested. Fixes within [RADIUS_M] of the
 * candidate's centre extend it; a fix farther away closes it, and a closed stay of at least
 * [MIN_STAY_MS] becomes one visit.
 *
 * The tracker asks for updates only after 100 m of movement, so while he sits still no fix
 * arrives and the stay's last fix is usually its first one. The fix that closes a stay is
 * therefore taken as the departure signal: he left at most [TRAVEL_ALLOWANCE_MS] before it.
 */
object PlaceClustering {
    const val RADIUS_M = 150.0
    const val MIN_STAY_MS = 15 * 60_000L
    const val MAX_ACCURACY_M = 200f
    const val TRAVEL_ALLOWANCE_MS = 20 * 60_000L

    private const val EARTH_RADIUS_M = 6_371_000.0

    fun step(candidate: PlaceCandidate?, fix: PlaceFix): ClusterStep {
        if (!usable(fix)) return ClusterStep(candidate, null)
        if (candidate == null) return ClusterStep(start(fix), null)
        // A late or repeated fix says nothing new about this stay.
        if (fix.atMs < candidate.lastAt) return ClusterStep(candidate, null)
        if (distanceM(candidate.lat, candidate.lng, fix.lat, fix.lng) <= RADIUS_M) {
            val n = candidate.fixes + 1
            return ClusterStep(
                PlaceCandidate(
                    lat = candidate.lat + (fix.lat - candidate.lat) / n,
                    lng = candidate.lng + (fix.lng - candidate.lng) / n,
                    firstAt = candidate.firstAt,
                    lastAt = fix.atMs,
                    fixes = n,
                ),
                null,
            )
        }
        return ClusterStep(start(fix), close(candidate, fix.atMs))
    }

    /** The stay [candidate] describes, ended by a far fix at [closingAt]; null when it was too short. */
    fun close(candidate: PlaceCandidate, closingAt: Long): ClosedStay? {
        val leftAt = maxOf(candidate.lastAt, closingAt - TRAVEL_ALLOWANCE_MS)
        if (leftAt - candidate.firstAt < MIN_STAY_MS) return null
        return ClosedStay(candidate.lat, candidate.lng, candidate.firstAt, leftAt)
    }

    private fun usable(fix: PlaceFix): Boolean =
        fix.accuracyM.isFinite() && fix.accuracyM >= 0f && fix.accuracyM <= MAX_ACCURACY_M &&
            fix.lat in -90.0..90.0 && fix.lng in -180.0..180.0

    private fun start(fix: PlaceFix) = PlaceCandidate(fix.lat, fix.lng, fix.atMs, fix.atMs, 1)

    /** Great-circle distance in metres. */
    fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2) * sin(dLng / 2)
        return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /** known_place key: lat/lng rounded to 3 decimals (about 110 m). Locale.ROOT keeps the dot in ru/az. */
    fun placeKey(lat: Double, lng: Double): String = String.format(Locale.ROOT, "%.3f,%.3f", lat, lng)

    fun fallbackLabel(lat: Double, lng: Double): String =
        "Place near " + String.format(Locale.ROOT, "%.2f,%.2f", lat, lng)

    /** The known place this stay belongs to: the nearest one within [RADIUS_M], if any. */
    fun nearestPlace(places: List<KnownPlaceEntity>, lat: Double, lng: Double): KnownPlaceEntity? =
        places.map { it to distanceM(lat, lng, it.lat, it.lng) }
            .filter { it.second <= RADIUS_M }
            .minByOrNull { it.second }
            ?.first

    /**
     * Label priority: the owner's name for the place, then the label it already has, then the
     * on-device reverse geocode, then "Place near <lat>,<lng>". [geocode] runs only when needed.
     */
    suspend fun chooseLabel(
        known: KnownPlaceEntity?,
        lat: Double,
        lng: Double,
        geocode: suspend (Double, Double) -> String?,
    ): PlaceLabel {
        // The owner's name and an earlier geocode both live in known_place.label, so either one
        // wins over a new lookup (and the owner's name is never overwritten).
        val existing = known?.label?.trim()?.takeIf { it.isNotEmpty() }
        if (existing != null) return PlaceLabel(existing, persist = true)
        val geocoded = geocode(lat, lng)?.trim()?.takeIf { it.isNotEmpty() }
        if (geocoded != null) return PlaceLabel(geocoded, persist = true)
        return PlaceLabel(fallbackLabel(lat, lng), persist = false)
    }

    /** A geocoded address as "street, district" (or locality when there is no district). */
    fun addressLabel(street: String?, subLocality: String?, locality: String?): String? =
        listOfNotNull(street, subLocality, locality)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(2)
            .joinToString(", ")
            .takeIf { it.isNotEmpty() }

    /** Splits [startMs, endMs] at local midnights, so each day's log holds its own share. */
    fun splitByDay(startMs: Long, endMs: Long, zone: ZoneId): List<DayPart> {
        if (endMs <= startMs) return listOf(DayPart(dayString(startMs, zone), startMs, endMs))
        val parts = mutableListOf<DayPart>()
        var cursor = startMs
        while (cursor < endMs && parts.size < MAX_DAY_PARTS) {
            val day = Instant.ofEpochMilli(cursor).atZone(zone).toLocalDate()
            val nextMidnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val partEnd = minOf(endMs, nextMidnight)
            parts += DayPart(day.toString(), cursor, partEnd)
            cursor = partEnd
        }
        return parts
    }

    private fun dayString(ms: Long, zone: ZoneId): String = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()

    private const val MAX_DAY_PARTS = 120
}
