package me.rerere.rikkahub.data.phone

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.AppUsageDayEntity
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity
import me.rerere.rikkahub.data.db.entity.PlaceVisitEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The day logs keep 90 days; places he named are kept whatever their age. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneLogRetentionTest {

    private lateinit var db: AppDatabase
    private val dao get() = db.phoneLogDao()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seed(day: LocalDate) {
        val d = day.toString()
        dao.upsertUsage(AppUsageDayEntity(day = d, packageName = "org.telegram.messenger", foregroundMs = 60_000, launches = 1))
        dao.insertVisit(PlaceVisitEntity(day = d, placeKey = "40.409,49.867", arrivedAt = 1, leftAt = 2, source = "fused"))
        dao.upsertCoverage(ObservationCoverageEntity(day = d, channel = "chat", coveredMinutes = 1440))
    }

    @Test
    fun `rows older than 90 days go and the last 90 days stay`() = runBlocking {
        val oldestKept = TODAY.minusDays(89)
        val tooOld = TODAY.minusDays(90)
        seed(TODAY)
        seed(oldestKept)
        seed(tooOld)

        val removed = PhoneLogRetention.prune(dao, TODAY, ZONE)

        assertEquals(3, removed)
        for (day in listOf(TODAY, oldestKept)) {
            assertEquals(1, dao.usageForDay(day.toString()).size)
            assertEquals(1, dao.visitsForDay(day.toString()).size)
            assertEquals(1, dao.coverageForDay(day.toString()).size)
        }
        assertTrue(dao.usageForDay(tooOld.toString()).isEmpty())
        assertTrue(dao.visitsForDay(tooOld.toString()).isEmpty())
        assertTrue(dao.coverageForDay(tooOld.toString()).isEmpty())
    }

    @Test
    fun `unnamed places not seen in 90 days go, named ones stay`() = runBlocking {
        val longAgo = PhoneDays.startMs(TODAY.minusDays(120), ZONE)
        val recent = PhoneDays.startMs(TODAY.minusDays(3), ZONE)
        dao.upsertPlace(KnownPlaceEntity(placeKey = "stale", lat = 40.0, lng = 49.0, visits = 2, lastSeenAt = longAgo))
        dao.upsertPlace(KnownPlaceEntity(placeKey = "named", label = "Grandma", namedByOwner = true, lat = 40.1, lng = 49.1, lastSeenAt = longAgo))
        dao.upsertPlace(KnownPlaceEntity(placeKey = "recent", lat = 40.2, lng = 49.2, lastSeenAt = recent))

        PhoneLogRetention.prune(dao, TODAY, ZONE)

        assertNull(dao.getPlace("stale"))
        assertNotNull(dao.getPlace("named"))
        assertNotNull(dao.getPlace("recent"))
    }

    private companion object {
        val ZONE: ZoneId = ZoneId.of("Asia/Baku")
        val TODAY: LocalDate = LocalDate.of(2026, 11, 22)
    }
}
