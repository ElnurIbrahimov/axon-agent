package me.rerere.rikkahub.data.db.dao

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ten-lens 2026-10-12 (improvement I2.2) - the daily maintenance pass collects memory
 * entities that lost every link (delete/consolidation drop links but never entity rows;
 * the EXISTS filter in entity queries only hid them).
 */
@RunWith(AndroidJUnit4::class)
class MemoryOrphanPruneTest {

    private lateinit var database: AppDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun orphansAreCollectedWhileLinkedEntitiesSurvive() = runBlocking {
        val raw = database.openHelper.writableDatabase
        raw.execSQL("INSERT INTO memoryentity (assistant_id, content) VALUES ('a1', 'User lives in Baku')")
        val memoryId = raw.query("SELECT id FROM memoryentity LIMIT 1").use { it.moveToFirst(); it.getInt(0) }
        raw.execSQL(
            "INSERT INTO memory_entities (assistant_id, name, normalized_name, type, created_at, updated_at) " +
                "VALUES ('a1','Baku','baku','place',0,0)"
        )
        raw.execSQL(
            "INSERT INTO memory_entities (assistant_id, name, normalized_name, type, created_at, updated_at) " +
                "VALUES ('a1','Orphan','orphan','place',0,0)"
        )
        val linkedId = raw.query("SELECT id FROM memory_entities WHERE normalized_name = 'baku'")
            .use { it.moveToFirst(); it.getInt(0) }
        raw.execSQL("INSERT INTO memory_entity_link (memory_id, entity_id) VALUES ($memoryId, $linkedId)")

        // dig 03 F30 - grace: rows newer than the cutoff survive even when link-less.
        raw.execSQL(
            "INSERT INTO memory_entities (assistant_id, name, normalized_name, type, created_at, updated_at) " +
                "VALUES ('a1','Fresh','fresh','place',${System.currentTimeMillis()},0)"
        )

        val pruned = database.memoryDao().pruneOrphanEntities(System.currentTimeMillis() - 5 * 60_000L)

        assertEquals(1, pruned)
        val remaining = raw.query("SELECT name FROM memory_entities ORDER BY name").use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList()
        }
        // The freshly created link-less row survives the grace window.
        assertEquals(listOf("Baku", "Fresh"), remaining)

        // Past the grace window nothing is left to collect except the (still fresh) row -
        // an aged cutoff collects it too.
        assertEquals(0, database.memoryDao().pruneOrphanEntities(System.currentTimeMillis() - 5 * 60_000L))
        assertEquals(1, database.memoryDao().pruneOrphanEntities(System.currentTimeMillis() + 60_000L))
    }
}
