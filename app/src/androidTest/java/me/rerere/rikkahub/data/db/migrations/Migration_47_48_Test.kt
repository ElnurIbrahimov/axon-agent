package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented migration test for v47 -> v48 ([Migration_47_48], improvement I2.3): adds
 * the nullable `message_at` to the embedding cache. dig 03 F2 - pre-column rows stay NULL
 * (the search COALESCEs to updated_at), so the migration performs no backfill write.
 */
@RunWith(AndroidJUnit4::class)
class Migration_47_48_Test {
    private val TEST_DB = "migration-47-48-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test
    fun migrate47To48_addsNullableMessageAt() {
        helper.createDatabase(TEST_DB, 47).apply {
            execSQL(
                "INSERT INTO MessageEmbeddingEntity (message_id, conversation_id, model, text_hash, vector, updated_at) " +
                    "VALUES ('m1', 'c1', 'model-a', 'hash-a', x'00', 12345)"
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, 48, true, Migration_47_48)

        db.query("SELECT message_at FROM MessageEmbeddingEntity WHERE message_id = 'm1'").use { cursor ->
            assertEquals(true, cursor.moveToFirst())
            assertEquals(true, cursor.isNull(0))
        }
    }
}
