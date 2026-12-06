package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AUTO_MIGRATION_SPECS
import me.rerere.rikkahub.data.db.LATEST_SCHEMA_VERSION
import me.rerere.rikkahub.data.db.MANUAL_MIGRATIONS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Audit 2026-10-18 P1.1.2 - the full migration chain, v1 -> latest.
 *
 * The old instrumented suite tested individual hops (11->12, 20->21, ...) but never opened a
 * v1 database and migrated it all the way to the current schema, so a removed/incomplete
 * hop could pass CI. This test walks the entire chain using the same migration lists as
 * production (AppDatabaseFactory) and validates the final schema.
 *
 * Execution needs an emulator: run via tools/verify-instrumented.sh --extended (nightly
 * lane). The JVM gate runs MigrationChainRobolectricTest instead (v1 -> latest with a chat
 * seeded in today's message format, plus later starts with more rows); this emulator test checks
 * the schema of an empty v1 file. AppDatabaseMigrationRegistryTest pins that this chain and the production registry
 * stay in sync.
 */
@RunWith(AndroidJUnit4::class)
class MigrationChainTest {

    private val testDb = "migration-chain-1-$LATEST_SCHEMA_VERSION"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        AUTO_MIGRATION_SPECS,
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migratesFromVersion1ToLatestAndValidatesSchema() {
        helper.createDatabase(testDb, 1).close()

        val db = helper.runMigrationsAndValidate(
            testDb,
            LATEST_SCHEMA_VERSION,
            true,
            *MANUAL_MIGRATIONS.toTypedArray(),
        )
        db.use { database ->
            database.query("PRAGMA user_version").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(LATEST_SCHEMA_VERSION, cursor.getInt(0))
            }
            // Columns added by late hand-written/auto migrations: their presence proves the
            // chain actually ran instead of a v1 database being stamped with a new version.
            val folderColumns = database.query("PRAGMA table_info(conversationentity)").use { cursor ->
                buildList {
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    while (cursor.moveToNext()) add(cursor.getString(nameIndex))
                }
            }
            assertTrue("folder_id from the v27 migration", folderColumns.contains("folder_id"))
            assertTrue("chat_model_id from the v30 migration", folderColumns.contains("chat_model_id"))

            val tables = database.query(
                "SELECT name FROM sqlite_master WHERE type='table'",
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
            assertTrue("message_node table exists", tables.contains("message_node"))
            assertTrue("her_project table exists", tables.contains("her_project"))
            assertTrue("ProviderTelemetryEntity table exists", tables.contains("ProviderTelemetryEntity"))
        }
    }
}
