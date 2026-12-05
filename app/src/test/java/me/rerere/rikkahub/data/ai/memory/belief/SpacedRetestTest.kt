package me.rerere.rikkahub.data.ai.memory.belief

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbe
import me.rerere.rikkahub.data.ai.memory.probes.ProbeResult
import me.rerere.rikkahub.data.ai.memory.probes.ProbeTypes
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 1.6 - spaced re-tests of Axon's own beliefs: when a belief is first tested (by kind), at
 * most ten a night ranked by need × (1 + overdue / interval), and what a result does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpacedRetestTest {

    private val day = 24L * 60 * 60 * 1000

    @Test
    fun `first interval by kind`() {
        assertEquals(7.0, SpacedRetest.firstIntervalDays("fact", hasSlot = false), 0.0)
        assertEquals(7.0, SpacedRetest.firstIntervalDays("preference", hasSlot = true), 0.0)
        assertEquals(14.0, SpacedRetest.firstIntervalDays("behavior", hasSlot = false), 0.0)
        assertEquals(30.0, SpacedRetest.firstIntervalDays("preference", hasSlot = false), 0.0)
        assertEquals(30.0, SpacedRetest.firstIntervalDays("procedure", hasSlot = false), 0.0)
        assertEquals(60.0, SpacedRetest.firstIntervalDays("person", hasSlot = false), 0.0)
        assertEquals(7.0, SpacedRetest.firstIntervalDays(null, hasSlot = false), 0.0)
    }

    @Test
    fun `an event is first tested the day after its day`() {
        val zone = ZoneId.of("Asia/Baku")
        val now = LocalDateTime.of(2026, 11, 22, 10, 0).atZone(zone).toInstant().toEpochMilli()
        val (at, interval) = SpacedRetest.firstTest("kind:event,event:2026-12-03", now, zone)
        assertEquals(LocalDate.of(2026, 12, 4).atStartOfDay(zone).toInstant().toEpochMilli(), at)
        assertTrue(interval > 11.0 && interval < 12.0)
        // An event already past is tested now.
        assertEquals(now, SpacedRetest.firstTest("kind:event,event:2026-11-01", now, zone).first)
        assertEquals(now + 60 * day, SpacedRetest.firstTest("kind:person", now, zone).first)
        assertEquals(now + 7 * day, SpacedRetest.firstTest("kind:preference,slot:owner.home_city", now, zone).first)
    }

    private fun due(id: Int, overdueDays: Double, interval: Double, now: Long, test: String? = "{}") = MemoryBeliefEntity(
        memoryId = id,
        sourceType = "said",
        conf0 = 0.85,
        confidence = 0.85,
        testJson = test,
        nextTestAt = now - (overdueDays * day).toLong(),
        testIntervalDays = interval,
        createdAt = 0L,
        updatedAt = 0L,
    )

    @Test
    fun `ten a night, the most overdue for its interval first`() {
        val now = 100 * day
        val rows = (1..15).map { due(it, overdueDays = it.toDouble(), interval = 30.0, now = now) } +
            due(40, overdueDays = 3.0, interval = 1.0, now = now) +
            due(41, overdueDays = 50.0, interval = 7.0, now = now, test = null) +
            due(42, overdueDays = -2.0, interval = 7.0, now = now)
        val picked = SpacedRetest.pick(rows, now)
        assertEquals(SpacedRetest.NIGHTLY_BUDGET, picked.size)
        // 3 days late on a 1-day interval beats 15 days late on a 30-day one.
        assertEquals(40, picked.first().memoryId)
        assertEquals(15, picked[1].memoryId)
        // No test, or not due yet: never picked.
        assertTrue(picked.none { it.memoryId == 41 || it.memoryId == 42 })
        // Need weighs in: unknown need is 0.5.
        val needed = SpacedRetest.pick(rows, now, need = { if (it == 1) 4.0 else null })
        assertEquals(1, needed.first().memoryId)
        assertEquals(0.5 * (1 + 3.0 / 1.0), SpacedRetest.priority(rows.first { it.memoryId == 40 }, now, null), 1e-9)
    }

    private fun probeBy(): EvidenceProbe = object : EvidenceProbe {
        override val type = ProbeTypes.CHAT_TOPIC
        override suspend fun check(params: JsonObject, window: LongRange): ProbeResult =
            when ((params["keywords"] as JsonArray).first().let { (it as JsonPrimitive).contentOrNull }) {
                "pass" -> ProbeResult(true, "chat mentioned it", 1.0)
                "fail" -> ProbeResult(false, "no chat about it", 1.0)
                else -> ProbeResult.notWatching("not watching")
            }
    }

    private fun chatTest(keyword: String) = RetestSpec(
        ProbeTypes.CHAT_TOPIC,
        buildJsonObject { putJsonArray("keywords") { add(JsonPrimitive(keyword)) } },
    ).toJson()

    private fun commitmentTest() = RetestSpec(ProbeTypes.COMMITMENT_DONE, buildJsonObject { put("id", "c1") }).toJson()

    private fun commitmentNotDone(): EvidenceProbe = object : EvidenceProbe {
        override val type = ProbeTypes.COMMITMENT_DONE
        override suspend fun check(params: JsonObject, window: LongRange): ProbeResult =
            ProbeResult(false, "still open", 1.0)
    }

    /** Sees everything and finds nothing: no mention, no call, no SMS, no visit. */
    private fun sawNothing(probeType: String): EvidenceProbe = object : EvidenceProbe {
        override val type = probeType
        override suspend fun check(params: JsonObject, window: LongRange): ProbeResult =
            ProbeResult(false, "nothing in the window", 1.0)
    }

    @Test
    fun `a missing mention, call or SMS is no evidence, but a hit still is`() = runBlocking {
        for (type in listOf(ProbeTypes.CHAT_TOPIC, ProbeTypes.CALL_WITH, ProbeTypes.SMS_WITH, ProbeTypes.APP_OPENED, ProbeTypes.VISITED)) {
            assertNull(type, SpacedRetest.evidenceOutcome(type, false))
            assertEquals(type, true, SpacedRetest.evidenceOutcome(type, true))
        }
        // A probe that can see a real "no" still says it.
        assertEquals(false, SpacedRetest.evidenceOutcome(ProbeTypes.COMMITMENT_DONE, false))
        assertEquals(false, SpacedRetest.evidenceOutcome(ProbeTypes.CALENDAR_KEPT, false))

        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MemoryRepository(db.memoryDao(), database = db)
            val ledger = repo.beliefs!!
            val now = System.currentTimeMillis()
            val sister = repo.addMemory("a1", "User's sister is Nigar").id
            val call = repo.addMemory("a1", "User calls his mother on Sundays").id
            val sms = repo.addMemory("a1", "User texts Ilqar about football").id
            ledger.scheduleTest(sister, chatTest("Nigar"), now - day, 60.0)
            ledger.scheduleTest(call, RetestSpec(ProbeTypes.CALL_WITH, buildJsonObject { put("contact", "Mom") }).toJson(), now - day, 7.0)
            ledger.scheduleTest(sms, RetestSpec(ProbeTypes.SMS_WITH, buildJsonObject { put("contact", "Ilqar") }).toJson(), now - day, 7.0)
            val runner = SpacedRetestRunner(
                ledger,
                db.beliefDao(),
                listOf(ProbeTypes.CHAT_TOPIC, ProbeTypes.CALL_WITH, ProbeTypes.SMS_WITH).associateWith { sawNothing(it) },
            )

            val night = runner.run(now)

            assertEquals(0, night.failed)
            for (id in listOf(sister, call, sms)) {
                assertTrue(db.beliefDao().evidenceFor(id).none { it.channel == EvidenceChannel.RETEST })
                val row = db.beliefDao().getBelief(id)!!
                assertNull(row.lastTestedAt)
                assertNull(row.labileUntil)
                assertEquals(0, row.testFails)
            }
            // Tried again after its own interval, not three days.
            assertTrue(db.beliefDao().getBelief(sister)!!.nextTestAt!! >= now + 60 * day)
        } finally {
            db.close()
        }
    }

    @Test
    fun `results become re-test evidence and not watching changes nothing`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MemoryRepository(db.memoryDao(), database = db)
            val ledger = repo.beliefs!!
            val now = System.currentTimeMillis()
            val ids = listOf("pass", "fail", "blind").map { keyword ->
                val id = repo.addMemory("a1", "User often talks about $keyword topics").id
                // A missed mention is no evidence (see below), so the failing test is a commitment's.
                ledger.scheduleTest(id, if (keyword == "fail") commitmentTest() else chatTest(keyword), now - day, 7.0)
                id
            }
            val (passId, failId, blindId) = ids
            val runner = SpacedRetestRunner(
                ledger,
                db.beliefDao(),
                mapOf(ProbeTypes.CHAT_TOPIC to probeBy(), ProbeTypes.COMMITMENT_DONE to commitmentNotDone()),
            )
            val night = runner.run(now)

            assertEquals(RetestNight(passed = 1, failed = 1, notWatching = 1, asked = 0), night)
            val passEvidence = db.beliefDao().evidenceFor(passId).single { it.channel == EvidenceChannel.RETEST }
            assertEquals(1, passEvidence.polarity)
            assertEquals("chat mentioned it", passEvidence.note)
            assertEquals(-1, db.beliefDao().evidenceFor(failId).single { it.channel == EvidenceChannel.RETEST }.polarity)
            assertTrue(db.beliefDao().evidenceFor(blindId).none { it.channel == EvidenceChannel.RETEST })
            // Pass doubles the interval; fail goes back to three days.
            assertEquals(14.0, db.beliefDao().getBelief(passId)!!.testIntervalDays!!, 0.0)
            assertEquals(3.0, db.beliefDao().getBelief(failId)!!.testIntervalDays!!, 0.0)
            // Not watching: tried again after its interval, no result recorded.
            val blind = db.beliefDao().getBelief(blindId)!!
            assertNull(blind.lastTestedAt)
            assertTrue(blind.nextTestAt!! >= now + 7 * day)
        } finally {
            db.close()
        }
    }

    @Test
    fun `an ask test queues one Check this question`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MemoryRepository(db.memoryDao(), database = db)
            val ledger = repo.beliefs!!
            val now = System.currentTimeMillis()
            val id = repo.addMemory("a1", "User lives in Berlin").id
            val ask = RetestSpec(ProbeTypes.ASK, JsonObject(emptyMap()), question = "Do you still live in Berlin?").toJson()
            ledger.scheduleTest(id, ask, now - day, 30.0)
            val runner = SpacedRetestRunner(ledger, db.beliefDao(), emptyMap())

            assertEquals(1, runner.run(now).asked)
            val card = BeliefMeta.obj(db.beliefDao().getBelief(id)!!.metaJson, BeliefMeta.CHECK_CARD)!!
            assertEquals("Do you still live in Berlin?", (card["question"] as JsonPrimitive).contentOrNull)
            // Not asked again before its interval.
            assertTrue(db.beliefDao().getBelief(id)!!.nextTestAt!! >= now + 30 * day)
            assertTrue(db.beliefDao().evidenceFor(id).none { it.channel == EvidenceChannel.RETEST })
        } finally {
            db.close()
        }
    }

    @Test
    fun `a stored test reads back`() {
        val json = RetestSpec(ProbeTypes.CALL_WITH, buildJsonObject { put("contact", "İlqar"); put("dir", "out") }).toJson()
        val spec = RetestSpec.parse(json)!!
        assertEquals(ProbeTypes.CALL_WITH, spec.type)
        assertEquals("İlqar", (spec.params["contact"] as JsonPrimitive).contentOrNull)
        assertNull(RetestSpec.parse("not json"))
        assertNull(RetestSpec.parse(null))
    }
}
