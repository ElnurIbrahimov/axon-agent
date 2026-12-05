package me.rerere.rikkahub.data.db.dao

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * dig 03 F15 - revision-trail retention: newest 50 per memory + everything within the window.
 */
@RunWith(AndroidJUnit4::class)
class MemoryMaintenancePruneTest {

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

    private fun revision(memoryId: Int, validTo: Long, content: String = "v") = MemoryRevisionEntity(
        memoryId = memoryId,
        content = content,
        validFrom = validTo - 10,
        validTo = validTo,
        reason = "edit",
        createdAt = validTo,
    )

    @Test
    fun pruneKeepsNewest50PerMemoryPlusRecent() = runBlocking {
        val now = System.currentTimeMillis()
        val old = now - 400L * 86_400_000
        val recent = now - 10L * 86_400_000
        val cutoff = now - 180L * 86_400_000

        val dao = database.memoryDao()
        // Memory 1: 60 old revisions -> 10 prunable (keep newest 50 despite age).
        for (i in 0 until 60) dao.insertRevision(revision(1, old + i))
        // Memory 2: 3 old + 1 recent -> the 3 old ones are prunable (only 3 < 50 keep).
        for (i in 0 until 3) dao.insertRevision(revision(2, old + i))
        dao.insertRevision(revision(2, recent))

        val pruned = dao.pruneRevisions(cutoff)

        // Retention = newest 50 per memory REGARDLESS of age, plus anything recent. Memory 1
        // loses its oldest 10; memory 2 (only 4 rows) keeps everything.
        assertEquals(10, pruned)
        assertEquals(50, dao.revisionsFor(1).size)
        assertEquals(4, dao.revisionsFor(2).size)
    }
}
