package me.rerere.rikkahub.data.ai.memory.surprise

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ForecastEntity
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.phone.CalendarInstance
import me.rerere.rikkahub.data.phone.CallRecord
import me.rerere.rikkahub.data.phone.PhoneRecordSource
import me.rerere.rikkahub.data.phone.SmsRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 2.3 - replay priority = need × gain (+ a day-seeded ε × 0.05), worked through by hand, and
 * the signals read from the database and the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReplayPriorityTest {

    private val zone = ZoneId.of("Asia/Baku")
    private val today = LocalDate.of(2026, 11, 22)
    private val now = today.atTime(3, 30).atZone(zone).toInstant().toEpochMilli()
    private val dayMs = 24L * 60 * 60 * 1000

    @Test
    fun `need is a noisy-or and uncertainty peaks at one half`() {
        assertEquals(0.0, ReplayPriority.need(emptyList()), 0.0)
        assertEquals(0.72, ReplayPriority.need(listOf(0.6, 0.3)), 1e-12)
        assertEquals(1 - 0.4 * 0.5 * 0.6, ReplayPriority.need(listOf(0.6, 0.5, 0.4)), 1e-12)
        assertEquals(0.5, ReplayPriority.uncertaintyGain(0.5), 1e-12)
        assertEquals(0.18, ReplayPriority.uncertaintyGain(0.9), 1e-12)
        assertEquals(0.0, ReplayPriority.uncertaintyGain(1.0), 0.0)
    }

    @Test
    fun `worked numbers with a seeded epsilon`() {
        val seed = today.toEpochDay()
        val signals = listOf(
            // Listed out of order: ε is drawn in memory id order whatever the input order.
            ReplaySignals(2, needs = mapOf("person" to 0.4), gains = mapOf("forecast_miss" to 0.7, "uncertain" to 0.42)),
            ReplaySignals(1, needs = mapOf("calendar" to 0.6, "recent_use" to 0.3), gains = mapOf("labile" to 0.6, "uncertain" to 0.5)),
            ReplaySignals(3, needs = emptyMap(), gains = mapOf("hypercorrection" to 0.8)),
            ReplaySignals(4, needs = mapOf("commitment" to 0.5), gains = mapOf("uncertain" to 0.0)),
        )
        val random = Random(seed)
        val eps1 = random.nextDouble()
        val eps2 = random.nextDouble()

        val items = ReplayPriority.rank(signals, seed, limit = 20)

        // #3 has no need and #4 nothing to learn: left out.
        assertEquals(listOf(1, 2), items.map { it.memoryId })
        val first = items[0]
        assertEquals(0.72, first.need, 1e-12)
        assertEquals(0.6, first.gain, 0.0)
        assertEquals(0.72 * 0.6 + eps1 * 0.05, first.priority, 1e-12)
        assertEquals("labile; calendar, recent_use", first.reason)
        val second = items[1]
        assertEquals(0.4, second.need, 1e-12)
        assertEquals(0.7, second.gain, 0.0)
        assertEquals(0.4 * 0.7 + eps2 * 0.05, second.priority, 1e-12)
        assertEquals("forecast_miss; person", second.reason)

        // The same day orders things the same way; the limit holds.
        assertEquals(items, ReplayPriority.rank(signals.reversed(), seed, limit = 20))
        assertEquals(listOf(1), ReplayPriority.rank(signals, seed, limit = 1).map { it.memoryId })
    }

    @Test
    fun `the top items go first in tonight's re-tests`() {
        val items = listOf(ReplayItem(7, 0.5, 0.6, 0.31, "labile"), ReplayItem(9, 0.4, 0.5, 0.2, "uncertain"))
        val need = ReplayPriority.retestNeed(items)
        assertEquals(1.31, need(7)!!, 1e-12)
        assertEquals(1.2, need(9)!!, 1e-12)
        assertNull(need(8))
    }

    private class Phone(private val calls: List<CallRecord>, private val events: List<CalendarInstance>) : PhoneRecordSource {
        override fun callsBetween(fromMs: Long, toMs: Long, limit: Int) = calls.filter { it.atMs in fromMs..toMs }
        override fun smsBetween(fromMs: Long, toMs: Long, limit: Int): List<SmsRecord>? = null
        override fun calendarBetween(fromMs: Long, toMs: Long, limit: Int) = events.filter { it.beginMs in fromMs..toMs }
    }

    @Test
    fun `signals come from the calendar, calls, use, labile beliefs and forecast misses`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val memories = db.memoryDao()
            suspend fun memory(content: String, tags: String? = null, lastUsedAt: Long? = null) =
                memories.insertMemory(MemoryEntity(assistantId = "global", content = content, tags = tags, lastUsedAt = lastUsedAt)).toInt()
            suspend fun belief(id: Int, confidence: Double, labileUntil: Long? = null, quiet: Boolean = false) =
                db.beliefDao().upsertBelief(
                    MemoryBeliefEntity(
                        memoryId = id, sourceType = "said", conf0 = confidence, confidence = confidence,
                        labileUntil = labileUntil, quiet = quiet, createdAt = 0L, updatedAt = 0L,
                    ),
                )

            val dinner = memory("Dinner with Ilqar on Friday", tags = "kind:event,event:2026-11-27")
            belief(dinner, confidence = 0.85, labileUntil = now + 3_600_000)
            val short = memory("He prefers short answers in research chats", lastUsedAt = now - dayMs)
            belief(short, confidence = 0.7)
            val quiet = memory("Something he asked never to bring up", lastUsedAt = now - dayMs)
            belief(quiet, confidence = 0.5, quiet = true)
            val archived = memory("An old plan", tags = "archived", lastUsedAt = now - dayMs)
            belief(archived, confidence = 0.5)
            val sure = memory("His name is Sam")
            belief(sure, confidence = 0.97)

            db.forecastDao().upsert(
                ForecastEntity(
                    id = "f1", madeAt = 0L, targetDay = "2026-11-20", area = ForecastAreas.AXON, type = "keeps_first_reply",
                    paramsJson = "{}", statement = "s", probability = 0.8, basedOn = "$short", status = ForecastStatus.MISS,
                    outcome = 0.0, brier = 0.64, scoredAt = now - 2 * dayMs,
                ),
            )
            val phone = Phone(
                calls = listOf(CallRecord("+994501234567", "İlqar Həsənov", "out", now - dayMs, 120)),
                events = emptyList(),
            )
            val replay = ReplayPriority(
                beliefDao = db.beliefDao(),
                memoryDao = memories,
                forecastDao = db.forecastDao(),
                behaviorDao = db.behaviorDao(),
                commitmentDao = db.commitmentDao(),
                phone = phone,
                zone = zone,
            )

            val signals = replay.signals(now).associateBy { it.memoryId }
            // Quiet and archived memories are never replayed.
            assertEquals(setOf(dinner, short, sure), signals.keys)
            assertEquals(setOf("calendar", "person"), signals.getValue(dinner).needs.keys)
            assertEquals(0.6, signals.getValue(dinner).gains.getValue("labile"), 0.0)
            assertEquals(setOf("recent_use"), signals.getValue(short).needs.keys)
            assertEquals(0.7, signals.getValue(short).gains.getValue("forecast_miss"), 0.0)
            assertEquals(emptySet<String>(), signals.getValue(sure).needs.keys)

            val top = replay.top(now)
            assertEquals(listOf(dinner, short), top.map { it.memoryId })
            assertEquals(1 - 0.4 * 0.6, top[0].need, 1e-12)
            assertEquals(0.6, top[0].gain, 0.0)
            assertEquals(0.3, top[1].need, 1e-12)
            assertEquals(0.7, top[1].gain, 0.0)
        } finally {
            db.close()
        }
    }
}
