package me.rerere.rikkahub.data.phone

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.db.entity.PlaceVisitEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The places log end to end against Room: visits and places written, raw fixes never kept. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaceVisitTrackerTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private val dao get() = db.phoneLogDao()
    private var geocodes = 0
    private val geocoder: suspend (Double, Double) -> String? = { _, _ -> geocodes++; "Nizami Street, Sabail" }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        PlaceVisitTracker.prefs(context).edit { clear() }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun fix(at: Long, lat: Double = HOME_LAT, lng: Double = HOME_LNG, accuracy: Float = 30f, enabled: Boolean = true) =
        PlaceVisitTracker.handleFix(context, dao, enabled, PlaceFix(lat, lng, accuracy, at), ZONE, geocoder)

    private fun storedKeys() = PlaceVisitTracker.prefs(context).all.keys

    @Test
    fun `a closed stay writes one visit and one place`() = runBlocking {
        fix(T0)
        fix(T0 + 8 * MIN, lat = HOME_LAT + 0.0004)
        fix(T0 + 17 * MIN, lat = HOME_LAT - 0.0003)
        assertTrue("nothing is logged while the stay is open", dao.visitsForDay(DAY).isEmpty())
        assertTrue(dao.allPlaces().isEmpty())

        val closed = fix(T0 + 25 * MIN, lat = OFFICE_LAT, lng = OFFICE_LNG)
        assertNotNull(closed)

        val visit = dao.visitsForDay(DAY).single()
        assertEquals(T0, visit.arrivedAt)
        assertEquals(T0 + 17 * MIN, visit.leftAt)
        assertEquals("fused", visit.source)
        assertEquals("Nizami Street, Sabail", visit.label)
        val place = dao.allPlaces().single()
        assertEquals(visit.placeKey, place.placeKey)
        assertEquals("40.409,49.867", place.placeKey)
        assertEquals(1, place.visits)
        assertEquals(T0 + 17 * MIN, place.lastSeenAt)
        assertEquals("Nizami Street, Sabail", place.label)
        assertFalse(place.namedByOwner)
    }

    @Test
    fun `a second stay at the same place reuses it and does not geocode again`() = runBlocking {
        fix(T0)
        fix(T0 + 3 * HOUR, lat = OFFICE_LAT, lng = OFFICE_LNG) // closes home
        // Back home, a little off the first centre (still within 150 m); closes the office stay.
        fix(T0 + 5 * HOUR, lat = HOME_LAT + 0.0006)
        assertEquals("home and office looked up once each", 2, geocodes)
        fix(T0 + 9 * HOUR, lat = OFFICE_LAT, lng = OFFICE_LNG) // closes the second home stay
        assertEquals("the second home stay reuses the place's label", 2, geocodes)
        val place = dao.allPlaces().single { it.placeKey == "40.409,49.867" }
        assertEquals(2, place.visits)
        assertEquals(2, dao.allPlaces().size)
        assertEquals(2, dao.visitsForDay(DAY).count { it.placeKey == place.placeKey })
    }

    @Test
    fun `raw fixes are never stored, only the candidate`() = runBlocking {
        repeat(10) { i -> fix(T0 + i * 4 * MIN, lat = HOME_LAT + if (i % 2 == 0) 0.0004 else -0.0004) }
        assertTrue("prefs hold the candidate only: ${storedKeys()}", PlaceVisitTracker.STATE_KEYS.containsAll(storedKeys()))
        val candidate = PlaceVisitTracker.readCandidate(PlaceVisitTracker.prefs(context))!!
        assertEquals(10, candidate.fixes)
        assertEquals(T0, candidate.firstAt)
        assertEquals(T0 + 36 * MIN, candidate.lastAt)
        assertTrue(dao.visitsForDay(DAY).isEmpty())
        assertTrue(dao.allPlaces().isEmpty())
    }

    @Test
    fun `a short stop writes nothing`() = runBlocking {
        fix(T0)
        fix(T0 + 6 * MIN, lat = OFFICE_LAT, lng = OFFICE_LNG)
        assertTrue(dao.visitsForDay(DAY).isEmpty())
        assertTrue(dao.allPlaces().isEmpty())
    }

    @Test
    fun `setting off writes nothing and drops the stay in progress`() = runBlocking {
        fix(T0, enabled = false)
        fix(T0 + 3 * HOUR, lat = OFFICE_LAT, lng = OFFICE_LNG, enabled = false)
        assertTrue(dao.visitsForDay(DAY).isEmpty())
        assertTrue(dao.allPlaces().isEmpty())
        assertTrue(storedKeys().isEmpty())

        // A stay begun while on is dropped when the switch goes off (or automations pause).
        fix(T0 + 4 * HOUR)
        fix(T0 + 5 * HOUR, enabled = false)
        assertNull(PlaceVisitTracker.readCandidate(PlaceVisitTracker.prefs(context)))
        fix(T0 + 8 * HOUR, lat = OFFICE_LAT, lng = OFFICE_LNG)
        assertTrue(dao.visitsForDay(DAY).isEmpty())
    }

    @Test
    fun `the switch and the automations pause gate the writes`() {
        val now = T0
        assertFalse(PhoneLogGate.placesOn(Settings(memoryPlacesVisited = false), now))
        assertTrue(PhoneLogGate.placesOn(Settings(memoryPlacesVisited = true), now))
        assertFalse(PhoneLogGate.placesOn(Settings(memoryPlacesVisited = true, automationsPausedUntilMs = now + HOUR), now))
        assertFalse(PhoneLogGate.usageOn(Settings(memoryUsageSummary = false), now))
        assertTrue(PhoneLogGate.usageOn(Settings(memoryUsageSummary = true), now))
    }

    @Test
    fun `a stay across midnight lands on both days`() = runBlocking {
        val evening = T0 + 14 * HOUR // 22:00
        fix(evening)
        fix(evening + 10 * HOUR, lat = OFFICE_LAT, lng = OFFICE_LNG) // left ~07:40 next day
        assertEquals(1, dao.visitsForDay(DAY).size)
        assertEquals(1, dao.visitsForDay(NEXT_DAY).size)
        assertEquals(1, dao.allPlaces().single().visits)
    }

    @Test
    fun `forgetting a place removes it and its visits`() = runBlocking {
        fix(T0)
        fix(T0 + 2 * HOUR, lat = OFFICE_LAT, lng = OFFICE_LNG)
        dao.insertVisit(PlaceVisitEntity(day = DAY, placeKey = "40.378,49.892", label = "Office", arrivedAt = T0 + 3 * HOUR, leftAt = T0 + 4 * HOUR, source = "fused"))
        val key = dao.allPlaces().single().placeKey

        PlaceVisitTracker.forgetPlace(dao, key)

        assertNull(dao.getPlace(key))
        assertTrue(dao.visitsForDay(DAY).none { it.placeKey == key })
        assertEquals("other places' visits stay", 1, dao.visitsForDay(DAY).size)
    }

    @Test
    fun `renaming a place names it for the owner and relabels its visits`() = runBlocking {
        fix(T0)
        fix(T0 + 2 * HOUR, lat = OFFICE_LAT, lng = OFFICE_LNG)
        val key = dao.allPlaces().single().placeKey

        assertTrue(PlaceVisitTracker.renamePlace(dao, key, "  Home "))
        assertFalse(PlaceVisitTracker.renamePlace(dao, key, " "))
        assertFalse(PlaceVisitTracker.renamePlace(dao, "0.000,0.000", "Nowhere"))

        val place = dao.getPlace(key)!!
        assertEquals("Home", place.label)
        assertTrue(place.namedByOwner)
        assertEquals("Home", dao.visitsForDay(DAY).single().label)

        // The next stay there keeps his name, with no lookup. (Back 5 min after the office fix,
        // so that blip is no stay of its own.)
        val before = geocodes
        fix(T0 + 2 * HOUR + 5 * MIN)
        fix(T0 + 5 * HOUR, lat = OFFICE_LAT, lng = OFFICE_LNG)
        assertEquals(before, geocodes)
        assertEquals(2, dao.visitsForDay(DAY).count { it.placeKey == key && it.label == "Home" })
        assertEquals(2, dao.getPlace(key)!!.visits)
    }

    @Test
    fun `without a geocode the visit reads Place near and the place stays unnamed`() = runBlocking {
        PlaceVisitTracker.handleFix(context, dao, true, PlaceFix(HOME_LAT, HOME_LNG, 30f, T0), ZONE) { _, _ -> null }
        PlaceVisitTracker.handleFix(context, dao, true, PlaceFix(OFFICE_LAT, OFFICE_LNG, 30f, T0 + 2 * HOUR), ZONE) { _, _ -> null }
        assertEquals("Place near 40.41,49.87", dao.visitsForDay(DAY).single().label)
        assertNull(dao.allPlaces().single().label)
        assertEquals("Place near 40.41,49.87", PlaceVisits.labelOf(dao.allPlaces().single()))
    }

    @Test
    fun `the stay in progress shows in the day's visits while the tracker runs`() = runBlocking {
        PlaceVisitTracker.markStarted(context, T0 - HOUR)
        dao.upsertPlace(KnownPlaceEntity(placeKey = "40.409,49.867", label = "Home", namedByOwner = true, lat = HOME_LAT, lng = HOME_LNG))
        fix(T0 + 14 * HOUR) // arrived home at 22:00; no departure fix yet
        val now = T0 + 27 * HOUR // 11:00 the next day
        val midnight = T0 + 16 * HOUR

        val stay = PlaceVisits.visitsOn(context, dao, LocalDate.parse(DAY), nowMs = now, zone = ZONE).single()
        assertEquals("Home", stay.label)
        assertEquals("40.409,49.867", stay.placeKey)
        assertEquals(T0 + 14 * HOUR, stay.arrivedAt)
        assertEquals("that day is over, so its share ends at midnight", midnight, stay.leftAt)

        val today = PlaceVisits.visitsOn(context, dao, LocalDate.parse(NEXT_DAY), nowMs = now, zone = ZONE).single()
        assertEquals(midnight, today.arrivedAt)
        assertNull("still there", today.leftAt)
        assertTrue("never stored", dao.visitsForDay(NEXT_DAY).isEmpty())
        assertTrue(PlaceVisits.visitsOn(dao, LocalDate.parse(NEXT_DAY)).isEmpty())

        // Stopped: no stay in progress.
        PlaceVisitTracker.markStopped(context, now)
        assertTrue(PlaceVisits.visitsOn(context, dao, LocalDate.parse(NEXT_DAY), nowMs = now, zone = ZONE).isEmpty())
    }

    @Test
    fun `running minutes count the tracker's on time for the day`() {
        val start = T0 + 2 * HOUR
        PlaceVisitTracker.markStarted(context, start)
        PlaceVisitTracker.markStopped(context, start + 90 * MIN)
        PlaceVisitTracker.markStarted(context, T0 + 23 * HOUR)
        assertEquals(90 + 60, PlaceVisitTracker.runningMinutes(context, T0, T0 + 24 * HOUR, nowMs = T0 + 30 * HOUR))
        assertEquals(6 * 60, PlaceVisitTracker.runningMinutes(context, T0 + 24 * HOUR, T0 + 48 * HOUR, nowMs = T0 + 30 * HOUR))
        assertTrue(PlaceVisitTracker.isRunning(context))
    }

    private companion object {
        const val MIN = 60_000L
        const val HOUR = 60 * MIN
        const val DAY = "2026-11-21"
        const val NEXT_DAY = "2026-11-22"
        const val HOME_LAT = 40.4093
        const val HOME_LNG = 49.8671
        const val OFFICE_LAT = 40.3777
        const val OFFICE_LNG = 49.8920
        val ZONE: ZoneId = ZoneId.of("Asia/Baku")

        /** 08:00 local on [DAY]. */
        val T0 = LocalDate.of(2026, 11, 21).atStartOfDay(ZONE).toInstant().toEpochMilli() + 8 * HOUR
    }
}
