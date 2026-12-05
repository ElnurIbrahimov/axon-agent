package me.rerere.rikkahub.data.sync

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.AppUsageDayEntity
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.ForecastEntity
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity
import me.rerere.rikkahub.data.db.entity.PlaceVisitEntity
import me.rerere.rikkahub.testsupport.SourcePin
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

/**
 * v63 - app usage, place visits, known places and coverage stay on the phone: the archive's
 * snapshot copy has those tables emptied, the live database keeps every row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupPrivateLogsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var live: AppDatabase

    @Before
    fun setUp() {
        context.deleteDatabase(SNAPSHOT)
        context.getDatabasePath(SNAPSHOT).parentFile!!.mkdirs()
        live = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        live.close()
        context.deleteDatabase(SNAPSHOT)
    }

    private fun count(db: AppDatabase, table: String): Long =
        db.openHelper.readableDatabase.query("SELECT count(*) FROM $table").use { it.moveToFirst(); it.getLong(0) }

    @Test
    fun `the archive copy has the day logs emptied and the live database keeps them`() = runBlocking {
        val logs = live.phoneLogDao()
        logs.upsertUsage(AppUsageDayEntity(day = DAY, packageName = "org.telegram.messenger", foregroundMs = 3_600_000, launches = 12))
        logs.insertVisit(PlaceVisitEntity(day = DAY, placeKey = PLACE, label = "Home", arrivedAt = 1_000, leftAt = 2_000, source = "fused"))
        logs.upsertPlace(KnownPlaceEntity(placeKey = PLACE, label = "Home", namedByOwner = true, lat = 40.409, lng = 49.867, visits = 5))
        logs.upsertCoverage(ObservationCoverageEntity(day = DAY, channel = "usage", coveredMinutes = 1_380))
        live.forecastDao().upsert(
            ForecastEntity(
                id = "f1", madeAt = 1, targetDay = DAY, area = "sleep", type = "binary", paramsJson = "{}",
                statement = "In bed before midnight", probability = 0.6, status = "open",
            ),
        )

        DatabaseBackup.createSnapshot(live.openHelper.writableDatabase, context.getDatabasePath(SNAPSHOT))
        val copy = Room.databaseBuilder(context, AppDatabase::class.java, SNAPSHOT).allowMainThreadQueries().build()
        try {
            assertEquals("the copy starts with the logs", 1L, count(copy, "app_usage_day"))
            DatabaseBackup.scrubPrivateLogs(copy.openHelper.writableDatabase)
            for (table in DatabaseBackup.PRIVATE_LOG_TABLES) {
                assertEquals("$table is empty in the archive copy", 0L, count(copy, table))
            }
            assertNotNull("everything else stays in the archive", copy.forecastDao().get("f1"))
        } finally {
            copy.close()
        }

        assertEquals(1, logs.usageForDay(DAY).size)
        assertEquals(1, logs.visitsForDay(DAY).size)
        assertNotNull(logs.getPlace(PLACE))
        assertEquals(1, logs.coverageForDay(DAY).size)
    }

    @Test
    fun `notification history is never in an archive, with or without the named places`() {
        // v65 - the 3-day notification history carries OTPs and private messages. Every archive
        // copy has it emptied (keys-included ones too); the live database keeps it.
        assertTrue("listed with the private logs", "notification_history" in DatabaseBackup.PRIVATE_LOG_TABLES)
        for (keepNamedPlaces in listOf(false, true)) {
            context.deleteDatabase(SNAPSHOT)
            live.openHelper.writableDatabase.execSQL(
                "INSERT INTO notification_history (`key`, package_name, label, title, text, sub_text, post_time_ms, action_titles) " +
                    "VALUES ('0|com.bank|7|null|1', 'com.bank', 'Bank', 'Your code', '492817 is your login code', '', 1000, '[]')",
            )
            DatabaseBackup.createSnapshot(live.openHelper.writableDatabase, context.getDatabasePath(SNAPSHOT))
            val copy = Room.databaseBuilder(context, AppDatabase::class.java, SNAPSHOT).allowMainThreadQueries().build()
            try {
                assertTrue("the copy starts with the history", count(copy, "notification_history") > 0L)
                DatabaseBackup.scrubPrivateLogs(copy.openHelper.writableDatabase, keepNamedPlaces = keepNamedPlaces)
                assertEquals("keepNamedPlaces=$keepNamedPlaces: no notification in the archive", 0L, count(copy, "notification_history"))
            } finally {
                copy.close()
            }
        }
        assertEquals("the live database keeps its history", 2L, count(live, "notification_history"))
    }

    @Test
    fun `scrubbed rows leave no bytes behind in the archive copy`() = runBlocking {
        // A DELETE only unlinks the cells: unless they are zeroed and the file rebuilt, the
        // deleted text stays in the free pages and rides the archive (cloud sync uploads it as is).
        val sql = live.openHelper.writableDatabase
        sql.execSQL(
            "INSERT INTO notification_history (`key`, package_name, label, title, text, sub_text, post_time_ms, action_titles) " +
                "VALUES ('0|com.bank|7|null|1', 'com.bank', 'Bank', 'Your code', '$OTP_MARKER is your login code', '', 1000, '[]')",
        )
        live.phoneLogDao().upsertUsage(AppUsageDayEntity(day = DAY, packageName = DAY_LOG_MARKER, foregroundMs = 60_000, launches = 1))
        live.conversationDao().insert(
            ConversationEntity(
                id = "secret", assistantId = "a1", title = INCOGNITO_MARKER, nodes = "[]", createAt = 1, updateAt = 1,
                chatSuggestions = "[]", isPinned = false, isEphemeral = true,
            ),
        )
        val file = context.getDatabasePath(SNAPSHOT)
        DatabaseBackup.createSnapshot(sql, file)
        val markers = listOf(OTP_MARKER, DAY_LOG_MARKER, INCOGNITO_MARKER)
        val before = file.readBytes()
        markers.forEach { assertTrue("the snapshot starts with $it", before.has(it)) }

        val copy = Room.databaseBuilder(context, AppDatabase::class.java, SNAPSHOT).allowMainThreadQueries().build()
        try {
            val db = copy.openHelper.writableDatabase
            // The host SQLite here zeroes deleted cells by default; the app's bundled build may
            // not, so start from that default and let the scrub turn it on itself.
            db.query("PRAGMA secure_delete = OFF").use { it.moveToFirst() }
            // What BackupManager runs on every exported archive, in its order.
            DatabaseBackup.scrubPrivateLogs(db)
            DatabaseBackup.scrubEphemeral(db)
            DatabaseBackup.vacuum(db)
        } finally {
            copy.close()
        }
        val after = file.readBytes()
        markers.forEach { assertFalse("$it is still in the archive's database bytes", after.has(it)) }

        val manager = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt")
        val ephemeral = manager.indexOf("if (!keepIncognito) DatabaseBackup.stripEphemeral(context, snapshot)")
        val vacuum = manager.indexOf("if (!keepIncognito) DatabaseBackup.vacuumSnapshot(context, snapshot)")
        assertTrue("every exported archive is VACUUMed after its scrubs ($ephemeral, $vacuum)", ephemeral in 0 until vacuum)
    }

    private fun ByteArray.has(text: String): Boolean {
        val needle = text.toByteArray(Charsets.UTF_8)
        return (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
    }

    @Test
    fun `a local-only copy keeps the day logs`() {
        // The pre-restore copy never leaves the phone; emptying its logs made every undo wipe
        // his named places and visit history.
        val manager = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt")
        assertTrue(
            SourcePin.contains(
                manager,
                "if (!keepIncognito) DatabaseBackup.stripPrivateLogs(context, snapshot, keepNamedPlaces = includeCredentials)",
            ),
        )
    }

    @Test
    fun `the places he named survive a keys-included archive, without visits`() = runBlocking {
        val logs = live.phoneLogDao()
        logs.upsertUsage(AppUsageDayEntity(day = DAY, packageName = "org.telegram.messenger", foregroundMs = 3_600_000, launches = 12))
        logs.insertVisit(PlaceVisitEntity(day = DAY, placeKey = PLACE, label = "Home", arrivedAt = 1_000, leftAt = 2_000, source = "fused"))
        logs.upsertPlace(
            KnownPlaceEntity(placeKey = PLACE, label = "Home", namedByOwner = true, lat = 40.409, lng = 49.867, visits = 5, lastSeenAt = 2_000),
        )
        logs.upsertPlace(KnownPlaceEntity(placeKey = OTHER_PLACE, lat = 40.5, lng = 49.9, visits = 2, lastSeenAt = 3_000))
        logs.upsertCoverage(ObservationCoverageEntity(day = DAY, channel = "usage", coveredMinutes = 1_380))

        DatabaseBackup.createSnapshot(live.openHelper.writableDatabase, context.getDatabasePath(SNAPSHOT))
        val copy = Room.databaseBuilder(context, AppDatabase::class.java, SNAPSHOT).allowMainThreadQueries().build()
        try {
            DatabaseBackup.scrubPrivateLogs(copy.openHelper.writableDatabase, keepNamedPlaces = true)

            val places = copy.phoneLogDao().allPlaces()
            assertEquals(listOf(PLACE), places.map { it.placeKey })
            val home = places.single()
            assertEquals("Home", home.label)
            assertEquals(40.409, home.lat, 0.0)
            assertEquals(49.867, home.lng, 0.0)
            assertEquals("no visit count rides along", 0, home.visits)
            assertNull("no last-seen time rides along", home.lastSeenAt)
            for (table in DatabaseBackup.PRIVATE_LOG_TABLES - "known_place") {
                assertEquals("$table is empty in the archive copy", 0L, count(copy, table))
            }
        } finally {
            copy.close()
        }
        assertEquals(5, logs.getPlace(PLACE)!!.visits)
    }

    private companion object {
        const val SNAPSHOT = "private-logs-snapshot.db"
        const val OTP_MARKER = "otp-marker-583920"
        const val DAY_LOG_MARKER = "com.daylog.marker4471"
        const val INCOGNITO_MARKER = "incognito-marker-9013"
        const val DAY = "2026-11-21"
        const val PLACE = "40.409,49.867"
        const val OTHER_PLACE = "40.5,49.9"
    }
}
