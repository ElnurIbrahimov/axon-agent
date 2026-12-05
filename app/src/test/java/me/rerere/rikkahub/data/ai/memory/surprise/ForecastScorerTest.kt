package me.rerere.rikkahub.data.ai.memory.surprise

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.belief.BeliefMeta
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel
import me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbe
import me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbes
import me.rerere.rikkahub.data.ai.memory.probes.ProbeResult
import me.rerere.rikkahub.data.ai.memory.probes.ProbeTypes
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.AppUsageDayEntity
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.db.entity.ForecastEntity
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity
import me.rerere.rikkahub.data.db.entity.PlaceVisitEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.phone.CalendarInstance
import me.rerere.rikkahub.data.phone.CallRecord
import me.rerere.rikkahub.data.phone.PhoneRecordSource
import me.rerere.rikkahub.data.phone.SmsRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 2.3 - the night scores every open forecast whose day is over, in code: each probe against
 * the day ("Bakı" is "bakı"), "I wasn't watching" below 60% coverage, a hit or a miss as evidence
 * on the beliefs it relied on, and three misses of one kind bring one miss-digest card.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ForecastScorerTest {

    private val zone = ZoneId.of("Asia/Baku")
    private val day = LocalDate.of(2026, 11, 20)
    private val dayBefore = day.minusDays(1)

    /** The ~03:30 night run after [day]: its window (to 04:00) counts as over. */
    private val now = day.plusDays(1).atTime(3, 30).atZone(zone).toInstant().toEpochMilli()
    private val dayMs = 24L * 60 * 60 * 1000

    private lateinit var db: AppDatabase
    private lateinit var ledger: BeliefLedger

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ledger = BeliefLedger(db.beliefDao()) { now }
    }

    @After
    fun tearDown() = db.close()

    private fun at(hour: Int, minute: Int = 0, on: LocalDate = day) = on.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private suspend fun open(
        id: String,
        type: String,
        params: String,
        p: Double,
        area: String = ForecastAreas.ROUTINE,
        basedOn: String? = null,
        on: LocalDate = day,
    ) = db.forecastDao().upsert(
        ForecastEntity(
            id = id,
            madeAt = 0L,
            targetDay = on.toString(),
            area = area,
            type = type,
            paramsJson = params,
            statement = "He does $id.",
            probability = p,
            baseline = 0.5,
            basedOn = basedOn,
            status = ForecastStatus.OPEN,
        ),
    )

    private fun scorer(probes: Map<String, EvidenceProbe>, ask: suspend (String) -> String? = { null }) =
        ForecastScorer(db.forecastDao(), ledger, db.beliefDao(), db.memoryDao(), probes, ask, zone)

    private class FakePhone(
        private val calls: List<CallRecord>?,
        private val sms: List<SmsRecord>?,
        private val events: List<CalendarInstance>?,
    ) : PhoneRecordSource {
        override fun callsBetween(fromMs: Long, toMs: Long, limit: Int) = calls?.filter { it.atMs in fromMs..toMs }
        override fun smsBetween(fromMs: Long, toMs: Long, limit: Int) = sms?.filter { it.atMs in fromMs..toMs }
        override fun calendarBetween(fromMs: Long, toMs: Long, limit: Int) = events?.filter { it.beginMs in fromMs..toMs }
    }

    private fun local(hour: Int, minute: Int) = LocalDateTime(2026, 11, 20, hour, minute)

    private fun message(role: MessageRole, text: String, hour: Int, minute: Int) =
        UIMessage(role = role, parts = listOf(UIMessagePart.Text(text)), createdAt = local(hour, minute))

    @Test
    fun `every probe is scored against the day`() = runBlocking {
        val chat = Conversation(
            assistantId = kotlin.uuid.Uuid.random(),
            title = "Trip",
            messageNodes = listOf(
                MessageNode.of(message(MessageRole.USER, "Sabah Bakıya gedirəm", 10, 5)),
                MessageNode.of(message(MessageRole.ASSISTANT, "Yaxşı yol", 10, 6)),
                MessageNode(
                    messages = listOf(
                        message(MessageRole.ASSISTANT, "first draft", 10, 7),
                        message(MessageRole.ASSISTANT, "second draft", 10, 8),
                    ),
                    selectIndex = 1,
                ),
            ),
        )
        val phone = FakePhone(
            calls = listOf(CallRecord("+994501234567", "İlqar Həsənov", "in", at(12), 60)),
            sms = emptyList(),
            events = listOf(CalendarInstance("Standup", at(10), at(10, 30), canceled = false)),
        )
        val log = db.phoneLogDao()
        log.upsertCoverage(ObservationCoverageEntity(day.toString(), "usage", 1440))
        log.upsertCoverage(ObservationCoverageEntity(day.toString(), "places", 1440))
        log.upsertCoverage(ObservationCoverageEntity(dayBefore.toString(), "usage", 720))
        log.upsertCoverage(ObservationCoverageEntity(dayBefore.toString(), "places", 864))
        log.upsertUsage(AppUsageDayEntity(day.toString(), "org.telegram.messenger", foregroundMs = 42 * 60_000L, launches = 3))
        log.insertVisit(PlaceVisitEntity(day = day.toString(), placeKey = "40.409,49.867", label = "bakı", arrivedAt = at(9, 12), leftAt = at(18), source = "fused"))
        db.commitmentDao().upsert(CommitmentEntity(id = "c-done", text = "Send the draft", status = "done", createdAt = 1, updatedAt = 2))
        db.commitmentDao().upsert(CommitmentEntity(id = "c-open", text = "Book tickets", status = "open", createdAt = 1, updatedAt = 2))

        open("topic", ProbeTypes.CHAT_TOPIC, """{"keywords":["Bakı"]}""", 0.8)
        open("first10", ProbeTypes.FIRST_CHAT_BEFORE, """{"hour":10}""", 0.7)
        open("first11", ProbeTypes.FIRST_CHAT_BEFORE, """{"hour":11}""", 0.7)
        open("az", ProbeTypes.LANGUAGE_USED, """{"lang":"az"}""", 0.6)
        open("ru", ProbeTypes.LANGUAGE_USED, """{"lang":"ru"}""", 0.2)
        open("keeps50", ProbeTypes.KEEPS_FIRST_REPLY, """{"min_share":0.5}""", 0.6)
        open("keeps80", ProbeTypes.KEEPS_FIRST_REPLY, """{"min_share":0.8}""", 0.6)
        open("done", ProbeTypes.COMMITMENT_DONE, """{"id":"c-done"}""", 0.7)
        open("notdone", ProbeTypes.COMMITMENT_DONE, """{"id":"c-open"}""", 0.7)
        open("standup", ProbeTypes.CALENDAR_KEPT, """{"title":"Standup","begin_ms":${at(10)}}""", 0.9)
        open("call", ProbeTypes.CALL_WITH, """{"contact":"Ilqar","dir":"any"}""", 0.6)
        open("sms", ProbeTypes.SMS_WITH, """{"contact":"Ilqar","dir":"out"}""", 0.3)
        open("app", ProbeTypes.APP_OPENED, """{"pkg":"org.telegram.messenger"}""", 0.9)
        open("min30", ProbeTypes.APP_MINUTES, """{"pkg":"org.telegram.messenger","min":30}""", 0.6)
        open("min60", ProbeTypes.APP_MINUTES, """{"pkg":"org.telegram.messenger","min":60}""", 0.6)
        open("visited", ProbeTypes.VISITED, """{"place":"Bakı"}""", 0.6)
        open("by10", ProbeTypes.AT_PLACE_BY, """{"place":"Bakı","hour":10}""", 0.6)
        open("by9", ProbeTypes.AT_PLACE_BY, """{"place":"Bakı","hour":9}""", 0.6)
        // The day before: usage saw half the day (not watching); places saw exactly 60% (watching).
        open("unwatched", ProbeTypes.APP_OPENED, """{"pkg":"org.telegram.messenger"}""", 0.9, on = dayBefore)
        open("edge", ProbeTypes.VISITED, """{"place":"bakı"}""", 0.3, on = dayBefore)
        // Today's forecast: its day is not over.
        open("today", ProbeTypes.CHAT_TOPIC, """{"keywords":["Bakı"]}""", 0.8, on = day.plusDays(1))

        val probes = EvidenceProbes.all(
            commitments = db.commitmentDao(),
            phoneLog = log,
            phone = phone,
            ownChats = { listOf(chat) },
            placeVisits = { date -> log.visitsForDay(date.toString()) },
            zone = zone,
        )
        assertEquals(20, scorer(probes).scoreOpen(now))

        val rows = db.forecastDao().all().associateBy { it.id }
        val expected = mapOf(
            "topic" to ForecastStatus.HIT,
            "first10" to ForecastStatus.MISS,
            "first11" to ForecastStatus.HIT,
            "az" to ForecastStatus.HIT,
            "ru" to ForecastStatus.HIT,
            "keeps50" to ForecastStatus.HIT,
            "keeps80" to ForecastStatus.MISS,
            "done" to ForecastStatus.HIT,
            "notdone" to ForecastStatus.MISS,
            "standup" to ForecastStatus.HIT,
            "call" to ForecastStatus.HIT,
            "sms" to ForecastStatus.HIT,
            "app" to ForecastStatus.HIT,
            "min30" to ForecastStatus.HIT,
            "min60" to ForecastStatus.MISS,
            "visited" to ForecastStatus.HIT,
            "by10" to ForecastStatus.HIT,
            "by9" to ForecastStatus.MISS,
            "unwatched" to ForecastStatus.ABSTAINED,
            "edge" to ForecastStatus.HIT,
            "today" to ForecastStatus.OPEN,
        )
        assertEquals(expected, rows.mapValues { it.value.status })

        assertEquals(1.0, rows.getValue("topic").outcome!!, 0.0)
        assertEquals(0.04, rows.getValue("topic").brier!!, 1e-9)
        assertEquals(0.0, rows.getValue("first10").outcome!!, 0.0)
        assertEquals(0.49, rows.getValue("first10").brier!!, 1e-9)
        assertEquals("first chat at 10:05", rows.getValue("first10").evidenceNote)
        assertEquals("no message in ru (wrote in az)", rows.getValue("ru").evidenceNote)
        assertEquals("kept the first reply in 1 of 2", rows.getValue("keeps80").evidenceNote)
        assertEquals("at Bakı from 09:12", rows.getValue("visited").evidenceNote)
        assertEquals("org.telegram.messenger: 42 min", rows.getValue("min60").evidenceNote)
        assertEquals(now, rows.getValue("topic").scoredAt)
        val unwatched = rows.getValue("unwatched")
        assertTrue(unwatched.evidenceNote!!.startsWith("I wasn't watching"))
        assertNull(unwatched.outcome)
        assertNull(unwatched.brier)
        assertNull(rows.getValue("today").scoredAt)
    }

    /** A probe whose answer the forecast's own params script: "o" the outcome, "cov" the coverage. */
    private class Scripted(override val type: String) : EvidenceProbe {
        override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
            val outcome = (params["o"] as? JsonPrimitive)?.booleanOrNull
            val coverage = (params["cov"] as? JsonPrimitive)?.doubleOrNull ?: 1.0
            return ProbeResult(outcome, "it was $outcome", coverage)
        }
    }

    private val scripted = listOf(
        ProbeTypes.CHAT_TOPIC, ProbeTypes.CALL_WITH, ProbeTypes.FIRST_CHAT_BEFORE, ProbeTypes.COMMITMENT_DONE,
    ).associateWith { Scripted(it) }

    private suspend fun memory(content: String, lastUsedAt: Long? = null): Int =
        db.memoryDao().insertMemory(MemoryEntity(assistantId = "global", content = content, lastUsedAt = lastUsedAt)).toInt()

    @Test
    fun `below 60 percent coverage it abstains, at 60 it scores`() = runBlocking {
        open("half", ProbeTypes.CHAT_TOPIC, """{"o":true,"cov":0.59}""", 0.8)
        open("enough", ProbeTypes.CHAT_TOPIC, """{"o":true,"cov":0.6}""", 0.8)
        open("blind", ProbeTypes.CHAT_TOPIC, """{"cov":1.0}""", 0.8)
        assertEquals(3, scorer(scripted).scoreOpen(now))
        val rows = db.forecastDao().all().associateBy { it.id }
        assertEquals(ForecastStatus.ABSTAINED, rows.getValue("half").status)
        assertEquals(ForecastStatus.HIT, rows.getValue("enough").status)
        // Watching, but no answer either way: no score.
        assertEquals(ForecastStatus.ABSTAINED, rows.getValue("blind").status)
    }

    @Test
    fun `a hit supports and a miss counts against the beliefs it relied on`() = runBlocking {
        val used = memory("He writes to Axon before ten", lastUsedAt = now - 2 * dayMs)
        val idle = memory("He keeps the first reply", lastUsedAt = now - 30 * dayMs)
        open("hit", ProbeTypes.CHAT_TOPIC, """{"o":true}""", 0.8, basedOn = "$used")
        // A check that sees a real "no" (he did not write before ten), not just silence.
        open("miss", ProbeTypes.FIRST_CHAT_BEFORE, """{"o":false}""", 0.8, basedOn = "$used,$idle,999")
        open("blind", ProbeTypes.CHAT_TOPIC, """{"o":false,"cov":0.3}""", 0.8, basedOn = "$idle")

        assertEquals(3, scorer(scripted).scoreOpen(now))

        val usedEvidence = db.beliefDao().evidenceFor(used).sortedBy { it.independenceKey }
        assertEquals(listOf("forecast:hit", "forecast:miss"), usedEvidence.map { it.independenceKey })
        assertTrue(usedEvidence.all { it.channel == EvidenceChannel.FORECAST })
        assertEquals(listOf(1, -1), usedEvidence.map { it.polarity })
        assertEquals(listOf(0.4, 0.5), usedEvidence.map { it.weight })
        val idleEvidence = db.beliefDao().evidenceFor(idle)
        assertEquals(listOf(-1), idleEvidence.map { it.polarity })
        assertTrue(db.beliefDao().evidenceFor(999).isEmpty())

        // Missed and used lately: open to rewriting for 48 hours. Missed but idle: left as it is.
        assertEquals(now + BeliefLedger.LABILE_MS, db.beliefDao().getBelief(used)!!.labileUntil)
        assertFalse((db.beliefDao().getBelief(idle)!!.labileUntil ?: 0L) > now)

        val rows = db.forecastDao().all().associateBy { it.id }
        assertEquals(0.64, rows.getValue("miss").brier!!, 1e-9)
        assertEquals(ForecastStatus.ABSTAINED, rows.getValue("blind").status)

        // A second night changes nothing: each forecast counts once.
        assertEquals(0, scorer(scripted).scoreOpen(now + dayMs))
        assertEquals(2, db.beliefDao().evidenceFor(used).size)
    }

    @Test
    fun `a forecast missed because nothing happened leaves its habits alone`() = runBlocking {
        val mother = memory("He calls his mother every Sunday", lastUsedAt = now - 2 * dayMs)
        val garden = memory("He talks about the garden most days", lastUsedAt = now - 2 * dayMs)
        val email = memory("He answers work email the same day", lastUsedAt = now - 2 * dayMs)
        // No call, no mention that day: he may simply not have. Scored as a miss, no evidence.
        open("no-call", ProbeTypes.CALL_WITH, """{"o":false}""", 0.8, basedOn = "$mother")
        open("no-mention", ProbeTypes.CHAT_TOPIC, """{"o":false}""", 0.9, basedOn = "$garden")
        // A commitment left undone is a real "no": it still counts against the belief.
        open("not-done", ProbeTypes.COMMITMENT_DONE, """{"o":false}""", 0.8, basedOn = "$email")

        assertEquals(3, scorer(scripted).scoreOpen(now))

        val rows = db.forecastDao().all().associateBy { it.id }
        assertEquals(ForecastStatus.MISS, rows.getValue("no-call").status)
        assertEquals(ForecastStatus.MISS, rows.getValue("no-mention").status)
        assertTrue(db.beliefDao().evidenceFor(mother).isEmpty())
        assertTrue(db.beliefDao().evidenceFor(garden).isEmpty())
        assertNull("not opened to rewriting either", db.beliefDao().getBelief(mother)?.labileUntil)
        assertEquals(listOf(-1), db.beliefDao().evidenceFor(email).map { it.polarity })
    }

    @Test
    fun `a presence forecast that happened against the odds still counts`() = runBlocking {
        val quiet = memory("He rarely calls on weekdays", lastUsedAt = now - 2 * dayMs)
        open("called", ProbeTypes.CALL_WITH, """{"o":true}""", 0.1, basedOn = "$quiet")

        assertEquals(1, scorer(scripted).scoreOpen(now))

        assertEquals(ForecastStatus.MISS, db.forecastDao().get("called")!!.status)
        assertEquals(listOf(-1), db.beliefDao().evidenceFor(quiet).map { it.polarity })
    }

    @Test
    fun `scored forecasts older than the cutoff are pruned, open ones stay`() = runBlocking {
        suspend fun row(id: String, status: String, madeAt: Long) = db.forecastDao().upsert(
            ForecastEntity(
                id = id, madeAt = madeAt, targetDay = day.toString(), area = ForecastAreas.ROUTINE,
                type = ProbeTypes.CHAT_TOPIC, paramsJson = "{}", statement = "He does $id.",
                probability = 0.7, baseline = 0.5, status = status,
            ),
        )
        val cutoff = now - 180 * dayMs
        row("old-hit", ForecastStatus.HIT, cutoff - 1)
        row("old-abstained", ForecastStatus.ABSTAINED, cutoff - dayMs)
        row("old-open", ForecastStatus.OPEN, cutoff - dayMs)
        row("recent-miss", ForecastStatus.MISS, cutoff + 1)

        assertEquals(2, db.forecastDao().pruneBefore(cutoff))

        assertEquals(setOf("old-open", "recent-miss"), db.forecastDao().all().map { it.id }.toSet())
    }

    private suspend fun scoredMiss(id: String, area: String, type: String, daysAgo: Int, basedOn: String?) = db.forecastDao().upsert(
        ForecastEntity(
            id = id,
            madeAt = 0L,
            targetDay = day.minusDays(daysAgo.toLong()).toString(),
            area = area,
            type = type,
            paramsJson = """{"place":"Office","hour":10}""",
            statement = "He is at the office by 10.",
            probability = 0.8,
            baseline = 0.5,
            basedOn = basedOn,
            status = ForecastStatus.MISS,
            outcome = 0.0,
            brier = 0.64,
            scoredAt = now - daysAgo * dayMs,
            evidenceNote = "not at Office before 10:00",
        ),
    )

    @Test
    fun `three misses of one kind in two weeks bring one miss digest`() = runBlocking {
        val office = memory("He is at the office by 10 on weekdays")
        db.beliefDao().insertBeliefIfAbsent(
            MemoryBeliefEntity(memoryId = office, sourceType = "did", conf0 = 0.8, confidence = 0.8, createdAt = 0L, updatedAt = 0L),
        )
        val prompts = mutableListOf<String>()
        val ask: suspend (String) -> String? = { prompt ->
            prompts += prompt
            """{"question":"Lately you got there after 11. Is it still true that you are at the office by 10?"}"""
        }
        scoredMiss("m1", ForecastAreas.PLACES, ProbeTypes.AT_PLACE_BY, 1, "$office")
        scoredMiss("m2", ForecastAreas.PLACES, ProbeTypes.AT_PLACE_BY, 2, "$office")
        // Older than two weeks: does not count.
        scoredMiss("old", ForecastAreas.PLACES, ProbeTypes.AT_PLACE_BY, 20, "$office")
        assertEquals(0, scorer(scripted, ask).scoreOpen(now))
        assertEquals(0, prompts.size)

        scoredMiss("m3", ForecastAreas.PLACES, ProbeTypes.AT_PLACE_BY, 3, "$office")
        // A bigger, newer group with no belief behind it cannot be asked about; the next one is.
        for (i in 1..4) scoredMiss("r$i", ForecastAreas.ROUTINE, ProbeTypes.FIRST_CHAT_BEFORE, 0, null)
        scorer(scripted, ask).scoreOpen(now)
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().contains("He is at the office by 10 on weekdays"))
        assertTrue(prompts.single().contains("failed 3 times"))
        val belief = db.beliefDao().getBelief(office)!!
        val card = BeliefMeta.obj(belief.metaJson, BeliefMeta.CHECK_CARD)!!
        assertEquals(
            "Lately you got there after 11. Is it still true that you are at the office by 10?",
            (card["question"] as JsonPrimitive).contentOrNull,
        )
        assertEquals("miss_digest", (card["from"] as JsonPrimitive).contentOrNull)
        assertEquals(now, BeliefMeta.long(belief.metaJson, ForecastScorer.DIGEST_AT_KEY))

        // The card waits and these misses were looked at: no second call.
        scorer(scripted, ask).scoreOpen(now + 60_000)
        assertEquals(1, prompts.size)
    }

    @Test
    fun `the digest question is checked`() {
        val s = scorer(scripted)
        assertNull(s.digestQuestion("""{"question":null}"""))
        assertNull(s.digestQuestion("""{"question":"Ok?"}"""))
        assertNull(s.digestQuestion("""{"question":"Do you still see the doctor every Monday?"}"""))
        assertEquals("Do you still run on Sundays?", s.digestQuestion("""Sure. {"question":"Do you still run on Sundays?"}"""))
    }
}
