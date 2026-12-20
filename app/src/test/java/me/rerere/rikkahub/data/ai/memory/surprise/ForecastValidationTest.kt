package me.rerere.rikkahub.data.ai.memory.surprise

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbe
import me.rerere.rikkahub.data.ai.memory.probes.ProbeChannels
import me.rerere.rikkahub.data.ai.memory.probes.ProbeResult
import me.rerere.rikkahub.data.ai.memory.probes.ProbeTypes
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.phone.CalendarInstance
import me.rerere.rikkahub.data.phone.CallRecord
import me.rerere.rikkahub.data.phone.PhoneRecordSource
import me.rerere.rikkahub.data.phone.SmsRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 2.3 - what code lets through of the forecast call's answer: known checks with valid params
 * on watched channels only, p clamped to [0.05, 0.95], at most two per area and seven in all,
 * based_on ids only from those offered, never health; and forecasts are made once a day, at its first run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ForecastValidationTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val zone = ZoneId.of("Asia/Baku")
    private val day = LocalDate.of(2026, 11, 23)
    private val window = ForecastWindow.of(day, zone)

    private val facts = ForecastFacts(
        window = window,
        watched = setOf(ProbeChannels.CHAT, ProbeChannels.CALLS, ProbeChannels.CALENDAR, ProbeChannels.USAGE, ProbeChannels.PLACES),
        commitmentIds = setOf("c1"),
        eventTitles = setOf("standup"),
        packages = setOf("org.telegram.messenger"),
        places = setOf("office", "40.409,49.867"),
        beliefIds = setOf(12, 15),
    )

    private fun item(
        area: String,
        type: String,
        params: String,
        statement: String = "He does the usual thing today.",
        p: String = "0.6",
        basedOn: String = "[]",
    ) = """{"area":"$area","type":"$type","params":$params,"statement":"$statement","p":$p,"based_on":$basedOn}"""

    private fun answer(vararg items: String) = """Here you go: {"forecasts":[${items.joinToString(",")}]} done"""

    private fun keywords(word: String) = """{"keywords":["$word"]}"""

    private fun parse(vararg items: String) = ForecastRules.parse(answer(*items), facts, zone)

    @Test
    fun `an unknown check is dropped and p is clamped`() {
        val drafts = parse(
            item("work", "chat_topic", keywords("Lighthouse"), p = "1.3"),
            item("work", "telepathy", "{}"),
            item("routine", "first_chat_before", """{"hour":10}""", p = "0.01"),
            item("axon", "keeps_first_reply", """{"min_share":0.8}""", p = "0.5"),
        )
        assertEquals(listOf("chat_topic", "first_chat_before", "keeps_first_reply"), drafts.map { it.type })
        assertEquals(listOf(0.95, 0.05, 0.5), drafts.map { it.probability })
        assertEquals("""{"hour":10}""", drafts[1].params.toString())
    }

    @Test
    fun `at most two per area and seven in all`() {
        val drafts = parse(
            item("work", "chat_topic", keywords("alpha")),
            item("work", "chat_topic", keywords("beta")),
            item("work", "chat_topic", keywords("gamma")),
            item("people", "call_with", """{"contact":"Ilqar","dir":"out"}"""),
            item("people", "chat_topic", keywords("Ilqar")),
            item("routine", "first_chat_before", """{"hour":10}"""),
            item("routine", "language_used", """{"lang":"az"}"""),
            item("places", "visited", """{"place":"Office"}"""),
            item("places", "at_place_by", """{"place":"office","hour":10}"""),
            item("axon", "keeps_first_reply", """{"min_share":0.8}"""),
        )
        assertEquals(7, drafts.size)
        assertEquals(2, drafts.count { it.area == ForecastAreas.WORK })
        assertFalse(drafts.any { it.params.toString().contains("gamma") })
        // The seventh slot went to the first place forecast; the rest wait for another night.
        assertEquals(listOf("work", "work", "people", "people", "routine", "routine", "places"), drafts.map { it.area })
    }

    @Test
    fun `based_on keeps only the habits offered`() {
        val drafts = parse(
            item("work", "chat_topic", keywords("Lighthouse"), basedOn = """[12, 99, "15", 12]"""),
            item("routine", "first_chat_before", """{"hour":9}""", basedOn = """["x"]"""),
            item("axon", "keeps_first_reply", """{"min_share":0.7}"""),
        )
        assertEquals(listOf(12, 15), drafts[0].basedOn)
        assertEquals(emptyList<Int>(), drafts[1].basedOn)
    }

    @Test
    fun `health is never forecast, in any of his languages`() {
        val drafts = parse(
            item("routine", "chat_topic", keywords("Lighthouse"), statement = "He goes to the doctor in the morning."),
            item("routine", "chat_topic", keywords("врач")),
            item("routine", "chat_topic", keywords("dataset"), statement = "Həkimə gedəcək."),
            item("work", "chat_topic", keywords("Lighthouse")),
            item("routine", "first_chat_before", """{"hour":9}"""),
            item("axon", "keeps_first_reply", """{"min_share":0.7}"""),
        )
        assertEquals(listOf("work", "routine", "axon"), drafts.map { it.area })
        for (word in listOf(
            "health", "ill", "doctor", "hospital", "medicine",
            "болезнь", "врач", "больница", "лекарства",
            "xəstə", "həkim", "xəstəxana", "dərman",
        )) {
            assertTrue(word, ForecastHealth.mentions("He talks about $word today"))
        }
        for (fine in listOf("Ilqar will call", "Bakı trip", "skills and billing", "Здорово!", "He kills the bug")) {
            assertFalse(fine, ForecastHealth.mentions(fine))
        }
    }

    @Test
    fun `fewer than three usable forecasts make none`() {
        val drafts = parse(
            item("work", "chat_topic", keywords("Lighthouse")),
            item("routine", "first_chat_before", """{"hour":9}"""),
            item("routine", "first_chat_before", """{"hour":9}"""),
        )
        assertEquals(emptyList<ForecastDraft>(), drafts)
        assertEquals(emptyList<ForecastDraft>(), ForecastRules.parse("no json at all", facts, zone))
    }

    @Test
    fun `params must fit the check and what was offered`() {
        fun draft(type: String, params: String) =
            ForecastRules.draftOf(ForecastRules.jsonObjectIn(item("work", type, params))!!, facts, zone)

        assertNull(draft("commitment_done", """{"id":"c9"}"""))
        assertTrue(draft("commitment_done", """{"id":"c1"}""") != null)
        assertNull(draft("app_opened", """{"pkg":"com.unknown.app"}"""))
        assertNull(draft("app_minutes", """{"pkg":"org.telegram.messenger","min":0}"""))
        assertTrue(draft("app_minutes", """{"pkg":"org.telegram.messenger","min":30}""") != null)
        assertNull(draft("visited", """{"place":"Gym"}"""))
        assertTrue(draft("visited", """{"place":"40.409,49.867"}""") != null)
        assertNull(draft("first_chat_before", """{"hour":25}"""))
        assertNull(draft("language_used", """{"lang":"de"}"""))
        assertNull(draft("call_with", """{"contact":"Ilqar","dir":"sideways"}"""))
        // SMS was not watched on the last days: no forecast can lean on it.
        assertNull(draft("sms_with", """{"contact":"Ilqar","dir":"any"}"""))
        assertNull(draft("calendar_kept", """{"title":"Standup","begin":"2026-11-25T10:00"}"""))
        assertNull(draft("calendar_kept", """{"title":"Lunch","begin":"2026-11-23T13:00"}"""))
        val kept = draft("calendar_kept", """{"title":"Standup","begin":"2026-11-23T10:00"}""")!!
        assertEquals(
            day.atTime(10, 0).atZone(zone).toInstant().toEpochMilli(),
            (kept.params["begin_ms"] as JsonPrimitive).content.toLong(),
        )
    }

    // --- generation -------------------------------------------------------------------------

    private class NoPhone : PhoneRecordSource {
        override fun callsBetween(fromMs: Long, toMs: Long, limit: Int): List<CallRecord>? = null
        override fun smsBetween(fromMs: Long, toMs: Long, limit: Int): List<SmsRecord>? = null
        override fun calendarBetween(fromMs: Long, toMs: Long, limit: Int): List<CalendarInstance>? = null
    }

    /** chat_topic over the past days: true 1-3 days back, unwatched 13-14 days back, false otherwise. */
    private inner class PastDays : EvidenceProbe {
        override val type = ProbeTypes.CHAT_TOPIC
        override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
            val date = java.time.Instant.ofEpochMilli(window.first).atZone(zone).toLocalDate()
            val back = day.toEpochDay() - date.toEpochDay()
            return when (back) {
                in 1L..3L -> ProbeResult(true, "yes", 1.0)
                13L, 14L -> ProbeResult.notWatching("off")
                else -> ProbeResult(false, "no", 1.0)
            }
        }
    }

    private fun at(hour: Int, minute: Int = 0) = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `forecasts are made at the day's first run, whatever the hour, once a day, with a habit baseline`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            db.commitmentDao().upsert(CommitmentEntity(id = "c1", text = "Send the Lighthouse draft", status = "open", createdAt = 1, updatedAt = 1))
            val prompts = mutableListOf<String>()
            val reply = answer(
                item("work", "chat_topic", keywords("Lighthouse"), p = "0.8"),
                item("commitments", "commitment_done", """{"id":"c1"}""", p = "0.4"),
                item("routine", "first_chat_before", """{"hour":10}"""),
                // Calls were not watched: dropped.
                item("people", "call_with", """{"contact":"Ilqar","dir":"any"}"""),
            )
            val forecasts = Forecasts(
                forecastDao = db.forecastDao(),
                phoneLogDao = db.phoneLogDao(),
                beliefDao = db.beliefDao(),
                memoryDao = db.memoryDao(),
                commitmentDao = db.commitmentDao(),
                journal = JournalStore(folder.newFolder("journal")),
                phone = NoPhone(),
                probes = mapOf(ProbeTypes.CHAT_TOPIC to PastDays()),
                ask = { prompt -> prompts += prompt; reply },
                zone = zone,
            )

            // The night pass drifted to 09:00: its first run of the day still makes them.
            assertEquals(3, forecasts.generate(at(9)))
            val rows = db.forecastDao().forDay(day.toString()).sortedBy { it.id }
            assertEquals(listOf("chat_topic", "commitment_done", "first_chat_before"), rows.map { it.type })
            assertTrue(rows.all { it.status == ForecastStatus.OPEN && it.madeAt == at(9) })
            assertEquals(listOf("2026-11-23#1", "2026-11-23#2", "2026-11-23#3"), rows.map { it.id })
            // 3 true of 12 days it could see (two were not watched).
            assertEquals(0.25, rows[0].baseline!!, 1e-9)
            // A one-off check has no habit; a check without a probe tonight is unknown.
            assertEquals(0.5, rows[1].baseline!!, 0.0)
            assertEquals(0.5, rows[2].baseline!!, 0.0)
            // The prompt offers what can be checked, and nothing the night was not watching.
            assertTrue(prompts.single().contains("id=c1"))
            assertTrue(prompts.single().contains("- commitment_done "))
            assertFalse(prompts.single().contains("- call_with "))
            assertTrue(prompts.single().length <= ForecastPrompt.PROMPT_MAX_CHARS)

            // Once the day has its forecasts, no second call, early or late.
            assertEquals(0, forecasts.generate(at(3, 30)))
            assertEquals(0, forecasts.generate(at(22)))
            assertEquals(1, prompts.size)
        } finally {
            db.close()
        }
    }

    /** Calls he made, answered only for the range asked, like the phone's call log. */
    private class Calls(private val log: List<CallRecord>) : PhoneRecordSource {
        override fun callsBetween(fromMs: Long, toMs: Long, limit: Int): List<CallRecord> = log.filter { it.atMs in fromMs..toMs }
        override fun smsBetween(fromMs: Long, toMs: Long, limit: Int): List<SmsRecord>? = null
        override fun calendarBetween(fromMs: Long, toMs: Long, limit: Int): List<CalendarInstance>? = null
    }

    @Test
    fun `a late first run does not see the day's own calls`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            (1..3).forEach { back ->
                db.phoneLogDao().upsertCoverage(
                    me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity(day.minusDays(back.toLong()).toString(), ProbeChannels.CALLS, 1440),
                )
            }
            val prompts = mutableListOf<String>()
            val forecasts = Forecasts(
                forecastDao = db.forecastDao(),
                phoneLogDao = db.phoneLogDao(),
                beliefDao = db.beliefDao(),
                memoryDao = db.memoryDao(),
                commitmentDao = db.commitmentDao(),
                journal = JournalStore(folder.newFolder("journal")),
                phone = Calls(
                    listOf(
                        CallRecord("+994 1", "Ilqar", "out", day.minusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), 60),
                        // Today at 15:00, before the night pass's late first run at 20:00.
                        CallRecord("+994 2", "Nigar", "out", at(15), 60),
                    ),
                ),
                probes = emptyMap(),
                ask = { prompt -> prompts += prompt; null },
                zone = zone,
            )

            forecasts.generate(at(20))

            assertTrue(prompts.single().contains("Ilqar"))
            assertFalse("the day being forecast is not an input", prompts.single().contains("Nigar"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `places are ranked by his visits in the two weeks before the day, not all-time or the day's own`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val logs = db.phoneLogDao()
            (1..3).forEach { back ->
                logs.upsertCoverage(
                    me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity(day.minusDays(back.toLong()).toString(), ProbeChannels.PLACES, 1440),
                )
            }
            // A place he went to fifty times long ago, and one he goes to now.
            logs.upsertPlace(me.rerere.rikkahub.data.db.entity.KnownPlaceEntity("1.000,2.000", label = "Old gym", lat = 1.0, lng = 2.0, visits = 50))
            logs.upsertPlace(me.rerere.rikkahub.data.db.entity.KnownPlaceEntity("3.000,4.000", label = "Office", lat = 3.0, lng = 4.0, visits = 3))
            fun visit(back: Long, key: String) = me.rerere.rikkahub.data.db.entity.PlaceVisitEntity(
                day = day.minusDays(back).toString(),
                placeKey = key,
                arrivedAt = day.minusDays(back).atTime(9, 0).atZone(zone).toInstant().toEpochMilli(),
                source = "fused",
            )
            logs.insertVisit(visit(1, "3.000,4.000"))
            logs.insertVisit(visit(2, "3.000,4.000"))
            // The day being forecast: a late first run must not count it.
            logs.insertVisit(visit(0, "1.000,2.000"))
            val prompts = mutableListOf<String>()
            val forecasts = Forecasts(
                forecastDao = db.forecastDao(),
                phoneLogDao = logs,
                beliefDao = db.beliefDao(),
                memoryDao = db.memoryDao(),
                commitmentDao = db.commitmentDao(),
                journal = JournalStore(folder.newFolder("journal")),
                phone = Calls(emptyList()),
                probes = emptyMap(),
                ask = { prompt -> prompts += prompt; null },
                zone = zone,
            )

            forecasts.generate(at(20))

            assertTrue(prompts.single(), prompts.single().contains("- Office (2 visits)"))
            assertFalse("no visit in the two weeks before the day", prompts.single().contains("Old gym"))
        } finally {
            db.close()
        }
    }
}
