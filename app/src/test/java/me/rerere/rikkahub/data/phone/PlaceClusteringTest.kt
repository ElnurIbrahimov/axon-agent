package me.rerere.rikkahub.data.phone

import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dwell clustering for the places log: visits only, built from fixes that are never kept. */
class PlaceClusteringTest {

    private val home = 40.4093 to 49.8671 // Baku
    private val office = 40.3777 to 49.8920 // ~4.2 km away

    private fun fix(at: Long, p: Pair<Double, Double> = home, accuracy: Float = 30f, dLat: Double = 0.0) =
        PlaceFix(p.first + dLat, p.second, accuracy, at)

    private fun cluster(fixes: List<PlaceFix>): Pair<PlaceCandidate?, List<ClosedStay>> {
        var candidate: PlaceCandidate? = null
        val closed = mutableListOf<ClosedStay>()
        for (f in fixes) {
            val step = PlaceClustering.step(candidate, f)
            candidate = step.candidate
            step.closed?.let { closed += it }
        }
        return candidate to closed
    }

    @Test
    fun `a stay of 15 minutes or more within 150 m is one visit`() {
        val (_, closed) = cluster(
            listOf(
                fix(0),
                fix(5 * MIN, dLat = 0.0004), // ~45 m
                fix(10 * MIN, dLat = -0.0003),
                fix(16 * MIN, dLat = 0.0002),
                fix(20 * MIN, office),
            ),
        )
        assertEquals(1, closed.size)
        val stay = closed.single()
        assertEquals(0L, stay.arrivedAt)
        assertEquals(16 * MIN, stay.leftAt)
        assertTrue(PlaceClustering.distanceM(stay.lat, stay.lng, home.first, home.second) < 50.0)
    }

    @Test
    fun `a short stop is not a visit`() {
        val (candidate, closed) = cluster(listOf(fix(0), fix(5 * MIN, dLat = 0.0003), fix(8 * MIN, office)))
        assertTrue(closed.isEmpty())
        // The far fix starts the next candidate.
        assertEquals(8 * MIN, candidate!!.firstAt)
    }

    @Test
    fun `a lone fix followed hours later by a far one is a stay until shortly before the far fix`() {
        // The tracker only hears a fix after 100 m of movement, so a night at home is one fix.
        val (_, closed) = cluster(listOf(fix(0), fix(10 * HOUR, office)))
        val stay = closed.single()
        assertEquals(0L, stay.arrivedAt)
        assertEquals(10 * HOUR - PlaceClustering.TRAVEL_ALLOWANCE_MS, stay.leftAt)
    }

    @Test
    fun `fixes while travelling every ten minutes make no visits`() {
        val route = (0..6).map { i -> PlaceFix(40.35 + i * 0.01, 49.80, 40f, i * 10 * MIN) }
        val (_, closed) = cluster(route)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `an inaccurate fix is ignored`() {
        val start = PlaceClustering.step(null, fix(0)).candidate!!
        // 300 m accuracy at the office: neither closes the stay nor moves it.
        val step = PlaceClustering.step(start, fix(20 * MIN, office, accuracy = 300f))
        assertNull(step.closed)
        assertEquals(start, step.candidate)
        // Nor does it start a candidate on its own.
        assertNull(PlaceClustering.step(null, fix(0, accuracy = 250f)).candidate)
        assertNull(PlaceClustering.step(null, fix(0, accuracy = Float.NaN)).candidate)
    }

    @Test
    fun `a late fix does not rewind the stay`() {
        val c = cluster(listOf(fix(0), fix(10 * MIN, dLat = 0.0003))).first!!
        val step = PlaceClustering.step(c, fix(5 * MIN, office))
        assertNull(step.closed)
        assertEquals(c, step.candidate)
    }

    @Test
    fun `only the candidate is carried between fixes, never the fixes`() {
        val fixes = (0 until 12).map { fix(it * 3 * MIN, dLat = if (it % 2 == 0) 0.0004 else -0.0004) }
        val (candidate, closed) = cluster(fixes)
        assertTrue(closed.isEmpty())
        candidate!!
        assertEquals(12, candidate.fixes)
        assertEquals(0L, candidate.firstAt)
        assertEquals(33 * MIN, candidate.lastAt)
        // The candidate is a fixed-size summary (centre, times, count): five fields whatever the fix count.
        assertEquals(5, PlaceCandidate::class.java.declaredFields.count { !java.lang.reflect.Modifier.isStatic(it.modifiers) })
        assertTrue(PlaceClustering.distanceM(candidate.lat, candidate.lng, home.first, home.second) < 10.0)
    }

    @Test
    fun `label priority is owner name, then existing label, then geocode, then Place near`() = runBlocking {
        var geocodes = 0
        val geocoder: suspend (Double, Double) -> String? = { _, _ -> geocodes++; "Nizami Street, Sabail" }
        val named = KnownPlaceEntity(placeKey = "40.409,49.867", label = "Home", namedByOwner = true, lat = 40.4093, lng = 49.8671)
        assertEquals(PlaceLabel("Home", persist = true), PlaceClustering.chooseLabel(named, 40.4093, 49.8671, geocoder))
        val geocodedBefore = named.copy(label = "Fountain Square", namedByOwner = false)
        assertEquals("Fountain Square", PlaceClustering.chooseLabel(geocodedBefore, 40.4093, 49.8671, geocoder).text)
        assertEquals("no lookup while a label exists", 0, geocodes)

        val unlabelled = named.copy(label = null, namedByOwner = false)
        assertEquals(PlaceLabel("Nizami Street, Sabail", persist = true), PlaceClustering.chooseLabel(unlabelled, 40.4093, 49.8671, geocoder))
        assertEquals(PlaceLabel("Nizami Street, Sabail", persist = true), PlaceClustering.chooseLabel(null, 40.4093, 49.8671, geocoder))
        assertEquals(2, geocodes)

        val fallback = PlaceClustering.chooseLabel(null, 40.4093, 49.8671) { _, _ -> null }
        assertEquals("Place near 40.41,49.87", fallback.text)
        assertFalse("the fallback is not stored as the place's name", fallback.persist)
    }

    @Test
    fun `keys and labels use a dot in every locale`() {
        val saved = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ru-RU"))
            assertEquals("40.409,49.867", PlaceClustering.placeKey(40.4093, 49.8671))
            assertEquals("Place near 40.41,49.87", PlaceClustering.fallbackLabel(40.4093, 49.8671))
        } finally {
            java.util.Locale.setDefault(saved)
        }
    }

    @Test
    fun `an address reads as street and district`() {
        assertEquals("Nizami Street, Sabail", PlaceClustering.addressLabel("Nizami Street", "Sabail", "Baku"))
        assertEquals("Nizami Street, Baku", PlaceClustering.addressLabel("Nizami Street", null, "Baku"))
        assertEquals("Baku", PlaceClustering.addressLabel(null, " ", "Baku"))
        assertNull(PlaceClustering.addressLabel(null, null, null))
    }

    @Test
    fun `the nearest known place within 150 m owns the stay`() {
        val a = KnownPlaceEntity(placeKey = "a", lat = 40.4093, lng = 49.8671)
        val b = KnownPlaceEntity(placeKey = "b", lat = 40.4100, lng = 49.8671) // ~78 m north
        assertEquals("a", PlaceClustering.nearestPlace(listOf(b, a), 40.4094, 49.8671)?.placeKey)
        assertNull(PlaceClustering.nearestPlace(listOf(a, b), office.first, office.second))
    }

    @Test
    fun `a stay across midnight is split into each day's share`() {
        val zone = ZoneId.of("Asia/Baku")
        val start = java.time.LocalDateTime.of(2026, 11, 20, 22, 0).atZone(zone).toInstant().toEpochMilli()
        val end = java.time.LocalDateTime.of(2026, 11, 21, 7, 30).atZone(zone).toInstant().toEpochMilli()
        val midnight = java.time.LocalDate.of(2026, 11, 21).atStartOfDay(zone).toInstant().toEpochMilli()
        val parts = PlaceClustering.splitByDay(start, end, zone)
        assertEquals(listOf("2026-11-20", "2026-11-21"), parts.map { it.day })
        assertEquals(start, parts[0].startMs)
        assertEquals(midnight, parts[0].endMs)
        assertEquals(midnight, parts[1].startMs)
        assertEquals(end, parts[1].endMs)
        assertNotNull(PlaceClustering.splitByDay(start, start + MIN, zone).singleOrNull())
    }

    private companion object {
        const val MIN = 60_000L
        const val HOUR = 60 * MIN
    }
}
