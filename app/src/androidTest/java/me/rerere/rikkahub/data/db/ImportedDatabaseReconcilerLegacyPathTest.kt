package me.rerere.rikkahub.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ten-lens 2026-10-12 (R2 F-01 + F-02) - regression tests for the LEGACY restore paths the
 * reconciler exists for, which no prior test covered:
 *
 *  - F-01 (NONE path): a genuinely old backup (no modern sentinel columns => user_version <= 24,
 *    e.g. upstream < 2.2.6 or old fork backups) is deliberately NOT stamped by the reconciler;
 *    Room replays the migration chain from the file's version. Pre-creating fork tables in
 *    their LATEST shape used to make the chain's plain ADD COLUMN steps (`stage` 35->36,
 *    `nudged_at` 45->46) crash with "duplicate column name".
 *  - F-02 (stamp path): the reconciler's memory backfills were gated on the wrong table-name
 *    case ("memoryentity" vs the real "MemoryEntity"), so a stamped restore kept a MemoryEntity
 *    missing up to 10 modern columns.
 *
 * The NONE fixture is built by executing the frozen app/schemas/.../24.json DDL checked in
 * under androidTest assets (schema exports are historical and never change, so a frozen copy
 * is the faithful source); the stamp fixture starts from a current Room database and downgrades
 * only the MemoryEntity table, keeping the sentinel columns so the file takes the stamp path.
 */
@RunWith(AndroidJUnit4::class)
class ImportedDatabaseReconcilerLegacyPathTest {

    private val TEST_DB = "reconciler-legacy-path-test"
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private val memoryBackfillColumns = listOf(
        "created_at", "updated_at", "last_used_at", "source_conversation_id",
        "embedding", "embedding_model", "pinned", "used_count", "reviewed_at", "tags",
    )

    @Before
    fun setUp() {
        context.deleteDatabase(TEST_DB)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(TEST_DB)
    }

    @Test
    fun nonePath_v24Fixture_isLeftForTheChain_thenReplaysAndEndsComplete() {
        createV24Fixture()

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(TEST_DB))

        // The NONE path must NOT stamp the file (the chain owns the upgrade), but it must have
        // created the fork tables in the shape the chain expects AT THAT POINT - i.e. WITHOUT
        // the later columns. Pre-fix they were created in latest shape and the chain's plain
        // ADD COLUMN crashed with "duplicate column name".
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(TEST_DB).absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { raw ->
            assertEquals("a NONE file must be left for Room's chain", 24, raw.version)
            assertTrue("fork research table created", tableExistsRaw(raw, "ResearchRunEntity"))
            assertFalse(
                "stage must NOT be pre-created (the chain adds it)",
                "stage" in columnsRaw(raw, "ResearchRunEntity"),
            )
            assertTrue("fork commitment table created", tableExistsRaw(raw, "commitment"))
            assertFalse(
                "nudged_at must NOT be pre-created (the chain adds it)",
                "nudged_at" in columnsRaw(raw, "commitment"),
            )
            assertFalse(
                "created_at must not exist on the v24 memory table yet",
                "created_at" in columnsRaw(raw, "MemoryEntity"),
            )
        }

        // The real open: walks 24 -> EXPECTED_VERSION. This used to crash with
        // "duplicate column name: stage" at the 35->36 hop.
        val room = AppDatabaseFactory.create(context, TEST_DB)
        try {
            val db = room.openHelper.writableDatabase
            assertEquals(ImportedDatabaseReconciler.EXPECTED_VERSION, db.version)
            assertEquals(
                "stage added exactly once by the chain",
                1,
                columns(db, "ResearchRunEntity").count { it == "stage" },
            )
            assertEquals(
                "nudged_at added exactly once by the chain",
                1,
                columns(db, "commitment").count { it == "nudged_at" },
            )
            for (col in memoryBackfillColumns) {
                assertTrue("MemoryEntity.$col must exist after the replay", col in columns(db, "MemoryEntity"))
            }
            // The old runtime failure was "no such column: created_at" on any memory read.
            db.query("SELECT id, content, created_at FROM MemoryEntity").use { c ->
                assertTrue("seeded memory row survives", c.moveToFirst())
                assertEquals("old memory", c.getString(c.getColumnIndex("content")))
            }
            db.query("SELECT title FROM ConversationEntity WHERE id = 'legacy-c1'").use { c ->
                assertTrue("seeded conversation survives", c.moveToFirst())
                assertEquals("legacy", c.getString(c.getColumnIndex("title")))
            }
        } finally {
            room.close()
        }
    }

    @Test
    fun stampPath_backupWithOldMemoryEntity_gainsEveryBackfillColumn() {
        createModernFixtureWithOldMemoryTable()

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(TEST_DB))

        // Stamp path: the reconciler must add every missing memory column itself.
        // Pre-fix the lowercase "memoryentity" table probe skipped all five guarded blocks.
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(TEST_DB).absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { raw ->
            assertEquals(ImportedDatabaseReconciler.EXPECTED_VERSION, raw.version)
            val cols = columnsRaw(raw, "MemoryEntity")
            for (col in memoryBackfillColumns) {
                assertTrue("MemoryEntity.$col must be backfilled on the stamp path", col in cols)
            }
            raw.rawQuery("SELECT content FROM MemoryEntity", null).use { c ->
                assertTrue("seeded memory row survives", c.moveToFirst())
                assertEquals("old memory", c.getString(0))
            }
        }

        // And the reconciled file opens through the real factory with the memory flow readable.
        val room = AppDatabaseFactory.create(context, TEST_DB)
        try {
            room.openHelper.writableDatabase.query("SELECT COUNT(*) FROM MemoryEntity").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
        } finally {
            room.close()
        }
    }

    // ------------------------------------------------------------------ fixtures

    /**
     * Writes a file that looks like a genuinely old backup: the frozen 24.json schema (13
     * entities, no modern sentinel columns), a seeded conversation + memory row, stamped
     * user_version 24. reconcileDatabaseFile must classify it NONE and leave the upgrade to
     * Room's migration chain.
     */
    private fun createV24Fixture() {
        val file = context.getDatabasePath(TEST_DB)
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { raw ->
            // The frozen schema lives in THIS test apk's assets - read it from the
            // instrumentation context, not the target app's (which has no such asset).
            val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
            val text = testAssets.open("schema-24-fixture.json").bufferedReader().use { it.readText() }
            val database = Json.parseToJsonElement(text).jsonObject["database"]!!.jsonObject
            database["entities"]!!.jsonArray.forEach { entEl ->
                val ent = entEl.jsonObject
                val name = ent["tableName"]!!.jsonPrimitive.content
                raw.execSQL(ent["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                (ent["indices"] as? JsonArray)?.forEach { idxEl ->
                    raw.execSQL(idxEl.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                }
            }
            database["setupQueries"]!!.jsonArray.forEach { raw.execSQL(it.jsonPrimitive.content) }
            raw.execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any?>("legacy-c1", "legacy", "[]", 1_000L, 1_000L),
            )
            raw.execSQL(
                "INSERT INTO MemoryEntity (assistant_id, content) VALUES (?, ?)",
                arrayOf<Any?>("assistant-legacy", "old memory"),
            )
            raw.version = 24
        }
    }

    /**
     * Start from a current (v46) Room database, then rebuild ONLY MemoryEntity in its old
     * (v27-v31) shape: the ConversationEntity sentinels stay present, so the file takes the
     * STAMP path and the guarded memory backfills are the only thing that can restore the
     * columns.
     */
    private fun createModernFixtureWithOldMemoryTable() {
        val room = AppDatabaseFactory.create(context, TEST_DB)
        try {
            room.openHelper.writableDatabase.execSQL(
                "INSERT INTO MemoryEntity (assistant_id, content) VALUES (?, ?)",
                arrayOf<Any?>("assistant-modern", "old memory"),
            )
        } finally {
            room.close() // checkpoint WAL so the raw handle below sees a settled file
        }

        SQLiteDatabase.openDatabase(
            context.getDatabasePath(TEST_DB).absolutePath,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { raw ->
            raw.execSQL("ALTER TABLE `MemoryEntity` RENAME TO `MemoryEntity_old`")
            raw.execSQL(
                "CREATE TABLE `MemoryEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `assistant_id` TEXT NOT NULL, `content` TEXT NOT NULL)"
            )
            raw.execSQL(
                "INSERT INTO `MemoryEntity` (id, assistant_id, content) SELECT id, assistant_id, content FROM `MemoryEntity_old`"
            )
            raw.execSQL("DROP TABLE `MemoryEntity_old`")
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun tableExistsRaw(db: SQLiteDatabase, table: String): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? COLLATE NOCASE", arrayOf(table))
            .use { it.moveToFirst() }

    private fun columnsRaw(db: SQLiteDatabase, table: String): List<String> =
        db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
            val i = c.getColumnIndex("name")
            generateSequence { if (c.moveToNext()) c.getString(i) else null }.toList()
        }

    private fun columns(db: SupportSQLiteDatabase, table: String): List<String> =
        db.query("PRAGMA table_info(`$table`)").use { c ->
            val i = c.getColumnIndex("name")
            generateSequence { if (c.moveToNext()) c.getString(i) else null }.toList()
        }
}
