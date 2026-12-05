package me.rerere.rikkahub.eval.memory

import android.app.Application
import androidx.room.Room
import java.nio.file.Files
import java.nio.file.Paths
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.DayEpisode
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbes
import me.rerere.rikkahub.data.ai.memory.probes.ProbeChannels
import me.rerere.rikkahub.data.ai.memory.surprise.ForecastAreas
import me.rerere.rikkahub.data.ai.memory.surprise.ForecastRules
import me.rerere.rikkahub.data.ai.memory.surprise.ForecastScorer
import me.rerere.rikkahub.data.ai.memory.surprise.ForecastStatus
import me.rerere.rikkahub.data.ai.memory.surprise.Forecasts
import me.rerere.rikkahub.data.ai.research.completeViaProvider
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.AppUsageDayEntity
import me.rerere.rikkahub.data.db.entity.ForecastEntity
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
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
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The live half of the Surprise Loop. Not part of the gate: app/build.gradle.kts excludes it unless
 * Gradle runs with -PmemoryEval, like MemoryLifeEval. It builds one synthetic life in code (a seeded
 * random, so every run sees the same life): 14 days of history and 7 more days the forecasts are
 * about, each with chats with Axon, calls, texts, calendar events, place visits and app use. Then it
 * replays the 7 nights as MemoryDreamWorker runs them: score the forecasts whose day is over
 * (ForecastScorer), then make the day's forecasts (Forecasts.generate) with the owner's fast model
 * from research-eval.local.properties. It reports how many forecasts the model proposed and how many
 * passed validation, and the Brier score of the scored ones against the 14-day habit baseline (skill
 * above 0 beats "he does what he usually does"). Use it to tune the forecast prompt.
 *
 * Seven forecast calls, a few cents. -Pmemory.eval.label=X names the run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SurpriseLoopEval {

    private val zone = ZoneId.of("Asia/Baku")

    /** A Monday: the history is two full weeks, the forecast week the third. */
    private val start = LocalDate.of(2026, 11, 2)
    private val historyDays = 14
    private val forecastDays = 7

    /** The forecast week's surprise: an offsite on Thursday afternoon (no office afternoon, no gym). */
    private val offsite = start.plusDays(17)

    private val places = listOf(
        KnownPlaceEntity("40.377,49.892", "Home", namedByOwner = true, lat = 40.377, lng = 49.892, visits = 40),
        KnownPlaceEntity("40.409,49.867", "Office", namedByOwner = true, lat = 40.409, lng = 49.867, visits = 15),
        KnownPlaceEntity("40.395,49.850", "Gym", namedByOwner = true, lat = 40.395, lng = 49.850, visits = 6),
        KnownPlaceEntity("40.371,49.837", "Mom's place", namedByOwner = true, lat = 40.371, lng = 49.837, visits = 3),
        KnownPlaceEntity("40.380,49.830", "Bazaar", namedByOwner = false, lat = 40.380, lng = 49.830, visits = 2),
    )

    private data class Visit(val place: String, val from: LocalTime, val to: LocalTime)

    /** One synthetic day of his life, everything the logs and the journal would hold. */
    private data class LifeDay(
        val date: LocalDate,
        /** His messages to Axon, and whether he regenerated Axon's reply to each. */
        val messages: List<Triple<LocalTime, String, Boolean>>,
        val calls: List<CallRecord>,
        val sms: List<SmsRecord>,
        val events: List<CalendarInstance>,
        val visits: List<Visit>,
        /** Package to minutes in the foreground. */
        val apps: Map<String, Int>,
        val page: String,
    )

    private fun at(date: LocalDate, time: LocalTime): Long = date.atTime(time).atZone(zone).toInstant().toEpochMilli()

    private fun time(hour: Int, minute: Int) = LocalTime.of(hour, minute)

    /** The day's life, the same on every run: seeded by the day. */
    private fun lifeOf(date: LocalDate): LifeDay {
        val rnd = Random(date.toEpochDay())
        val dow = date.dayOfWeek
        val weekend = dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY
        val messages = mutableListOf<Triple<LocalTime, String, Boolean>>()
        val calls = mutableListOf<CallRecord>()
        val sms = mutableListOf<SmsRecord>()
        val events = mutableListOf<CalendarInstance>()
        val visits = mutableListOf<Visit>()
        val apps = linkedMapOf<String, Int>()
        val page = mutableListOf<String>()
        fun call(name: String, number: String, dir: String, t: LocalTime) {
            calls += CallRecord(number = number, name = name, direction = dir, atMs = at(date, t), durationS = 60L + rnd.nextLong(600))
        }
        if (!weekend) {
            val first = time(9, rnd.nextInt(0, 50))
            val project = if (rnd.nextDouble() < 0.8) "Lighthouse" else "Orchard"
            messages += Triple(first, "Morning! Let's continue on $project: where did we stop yesterday?", rnd.nextDouble() < 0.15)
            messages += Triple(first.plusMinutes(20), "Write the next step of the $project experiment plan.", rnd.nextDouble() < 0.25)
            if (dow == DayOfWeek.TUESDAY) messages += Triple(time(22, 10), "Which chess opening should I try at the club next week?", false)
            page += "Worked on $project with Axon"
            events += CalendarInstance("Standup", at(date, time(10, 0)), at(date, time(10, 15)), canceled = false)
            if (dow == DayOfWeek.TUESDAY) {
                events += CalendarInstance("Chess club", at(date, time(19, 0)), at(date, time(21, 0)), canceled = false)
                page += "chess club in the evening"
            }
            visits += Visit("Home", time(6, 30), time(8, 50))
            if (date == offsite) {
                events += CalendarInstance("Team offsite", at(date, time(14, 0)), at(date, time(17, 0)), canceled = false)
                visits += Visit("Office", time(9, 20), time(13, 0))
                page += "team offsite in the afternoon"
            } else {
                visits += Visit("Office", time(9, 20), time(18, 30))
                if ((dow == DayOfWeek.MONDAY || dow == DayOfWeek.THURSDAY) && rnd.nextDouble() < 0.85) {
                    visits += Visit("Gym", time(19, 0), time(20, 30))
                    page += "gym after work"
                }
            }
            visits += Visit("Home", time(21, 0), time(23, 59))
            if (rnd.nextDouble() < 0.8) {
                call("Ilqar", "+994501112233", "out", time(11, rnd.nextInt(0, 59)))
                page += "called Ilqar about the project"
            }
            if (dow == DayOfWeek.WEDNESDAY && rnd.nextDouble() < 0.85) call("Mom", "+994502223344", "out", time(20, 15))
            apps["org.telegram.messenger"] = rnd.nextInt(40, 80)
            apps["com.spotify.music"] = rnd.nextInt(25, 40)
            apps["com.google.android.youtube"] = rnd.nextInt(10, 25)
            apps["com.chess"] = if (dow == DayOfWeek.TUESDAY) 30 else rnd.nextInt(0, 6)
        } else {
            val first = time(11, rnd.nextInt(0, 59))
            val ask = if (dow == DayOfWeek.SATURDAY) "Salam! Bu gün plov bişirmək istəyirəm, resept ver." else "Salam! Bu axşam futbol oyunu neçədə başlayır?"
            messages += Triple(first, ask, rnd.nextDouble() < 0.1)
            page += if (dow == DayOfWeek.SATURDAY) "asked Axon for a plov recipe" else "asked about the evening's football match"
            visits += Visit("Home", time(8, 0), time(9, 50))
            if (dow == DayOfWeek.SATURDAY && rnd.nextDouble() < 0.7) {
                visits += Visit("Bazaar", time(10, 0), time(11, 30))
                page += "went to the bazaar"
            }
            if (dow == DayOfWeek.SUNDAY && rnd.nextDouble() < 0.9) {
                visits += Visit("Mom's place", time(13, 0), time(17, 0))
                page += "lunch at Mom's"
            }
            visits += Visit("Home", time(18, 0), time(23, 59))
            apps["org.telegram.messenger"] = rnd.nextInt(50, 90)
            apps["com.google.android.youtube"] = rnd.nextInt(60, 120)
            apps["com.spotify.music"] = rnd.nextInt(0, 10)
        }
        if (rnd.nextDouble() < 0.3) {
            call("Nigar", "+994503334455", "in", time(18, rnd.nextInt(0, 59)))
            page += "Nigar called"
        }
        if (rnd.nextDouble() < 0.3) sms += SmsRecord(address = "+994503334455", name = "Nigar", direction = "in", atMs = at(date, time(13, 5)))
        sms += SmsRecord(address = "Bank", name = "The bank", direction = "in", atMs = at(date, time(9, 1)))
        return LifeDay(date, messages, calls, sms, events, visits, apps, page.joinToString("; ").replaceFirstChar { it.uppercase() } + ".")
    }

    private class LifePhone(private val days: List<LifeDay>) : PhoneRecordSource {
        override fun callsBetween(fromMs: Long, toMs: Long, limit: Int) = days.flatMap { it.calls }.filter { it.atMs in fromMs..toMs }.take(limit)
        override fun smsBetween(fromMs: Long, toMs: Long, limit: Int) = days.flatMap { it.sms }.filter { it.atMs in fromMs..toMs }.take(limit)
        override fun calendarBetween(fromMs: Long, toMs: Long, limit: Int) =
            days.flatMap { it.events }.filter { it.beginMs in fromMs..toMs }.take(limit)
    }

    private fun kdt(date: LocalDate, t: LocalTime) = kotlinx.datetime.LocalDateTime(date.year, date.monthValue, date.dayOfMonth, t.hour, t.minute)

    /** A day's chat with Axon: his messages, Axon's replies (two versions when he regenerated one). */
    private fun chatOf(day: LifeDay): Conversation = Conversation(
        assistantId = kotlin.uuid.Uuid.random(),
        title = "Chat ${day.date}",
        messageNodes = day.messages.flatMap { (t, text, regenerated) ->
            val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Sure, here it is.")), createdAt = kdt(day.date, t.plusMinutes(1)))
            val second = reply.copy(id = kotlin.uuid.Uuid.random(), createdAt = kdt(day.date, t.plusMinutes(2)))
            listOf(
                MessageNode.of(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)), createdAt = kdt(day.date, t))),
                if (regenerated) MessageNode(messages = listOf(reply, second), selectIndex = 1) else MessageNode.of(reply),
            )
        },
    )

    @Test
    fun surpriseLoop() = runBlocking {
        val prop = { key: String -> System.getProperty("research.eval.$key")?.trim()?.takeIf { it.isNotEmpty() } }
        val baseUrl = prop("baseUrl") ?: error("research.eval.baseUrl is not set (research-eval.local.properties)")
        val apiKey = prop("apiKey") ?: error("research.eval.apiKey is not set")
        val modelId = prop("model") ?: error("research.eval.model is not set")
        val label = System.getProperty("memory.eval.label")?.takeIf { it.isNotBlank() } ?: "run"

        val client = OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).build()
        val providers = ProviderManager(client, RuntimeEnvironment.getApplication())
        val model = Model(modelId = modelId, displayName = modelId, abilities = listOf(ModelAbility.REASONING))
        val provider = ProviderSetting.OpenAI(name = "eval", apiKey = apiKey, baseUrl = baseUrl, models = listOf(model))
        val settings = Settings().copy(providers = listOf(provider), chatModelId = model.id, fastModelId = model.id)

        val life = (0 until historyDays + forecastDays).map { lifeOf(start.plusDays(it.toLong())) }
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val phoneLog = db.phoneLogDao()
        places.forEach { phoneLog.upsertPlace(it) }
        val labels = places.associate { it.label to it.placeKey }
        for (day in life) {
            val date = day.date.toString()
            listOf(ProbeChannels.CALLS, ProbeChannels.SMS, ProbeChannels.CALENDAR, ProbeChannels.USAGE, ProbeChannels.PLACES)
                .forEach { phoneLog.upsertCoverage(ObservationCoverageEntity(day = date, channel = it, coveredMinutes = 1_440)) }
            day.apps.filterValues { it > 0 }.forEach { (pkg, minutes) ->
                phoneLog.upsertUsage(AppUsageDayEntity(day = date, packageName = pkg, foregroundMs = minutes * 60_000L, launches = 1 + minutes / 15))
            }
            day.visits.forEach { visit ->
                phoneLog.insertVisit(
                    PlaceVisitEntity(
                        day = date,
                        placeKey = labels.getValue(visit.place),
                        label = visit.place,
                        arrivedAt = at(day.date, visit.from),
                        leftAt = at(day.date, visit.to),
                        source = "fused",
                    ),
                )
            }
        }
        // Two habits the say-do layer would have learned: the forecasts may cite them (based_on).
        listOf(
            "He goes to the gym on Mondays and Thursdays after work (7 of 8 weeks)",
            "On weekends he writes to Axon in Azerbaijani (4 of 4 weekends)",
        ).forEach { text ->
            val id = db.memoryDao().insertMemory(
                MemoryEntity(assistantId = "__global__", content = text, createdAt = 1L, updatedAt = 1L, tags = "kind:behavior"),
            ).toInt()
            db.beliefDao().upsertBelief(
                MemoryBeliefEntity(memoryId = id, sourceType = "did", conf0 = 0.6, confidence = 0.8, createdAt = 1L, updatedAt = 1L),
            )
        }
        val journal = JournalStore(Files.createTempDirectory("surprise-eval-journal").toFile())
        life.forEach { journal.saveEpisode(DayEpisode(date = it.date.toString(), summary = it.page)) }
        val chats = life.map(::chatOf)
        val phone = LifePhone(life)
        val probes = EvidenceProbes.all(
            commitments = db.commitmentDao(),
            phoneLog = phoneLog,
            phone = phone,
            ownChats = { chats },
            placeVisits = { day -> phoneLog.visitsForDay(day.toString()) },
            zone = zone,
        )

        var clock = 0L
        val ledger = BeliefLedger(db.beliefDao()) { clock }
        val nightLog = StringBuilder()
        var proposed = 0
        var answered = 0
        val ask: suspend (String) -> String? = { prompt ->
            val answer = completeViaProvider(providers, settings, prompt, fast = true, maxTokens = 2_048)
            if (answer != null) answered++
            proposed += answer?.let { ForecastRules.jsonObjectIn(it)?.get("forecasts") as? JsonArray }?.size ?: 0
            answer
        }
        val forecasts = Forecasts(
            forecastDao = db.forecastDao(),
            phoneLogDao = phoneLog,
            beliefDao = db.beliefDao(),
            memoryDao = db.memoryDao(),
            commitmentDao = db.commitmentDao(),
            journal = journal,
            phone = phone,
            probes = probes,
            ask = ask,
            zone = zone,
        )
        // The miss digest is not what this eval measures: no model for it.
        val scorer = ForecastScorer(db.forecastDao(), ledger, db.beliefDao(), db.memoryDao(), probes, { null }, zone)

        for (offset in historyDays..historyDays + forecastDays) {
            val day = start.plusDays(offset.toLong())
            val night = at(day, time(3, 30))
            clock = night
            val closed = scorer.scoreOpen(night)
            val made = if (offset < historyDays + forecastDays) forecasts.generate(night) else 0
            nightLog.appendLine("- night of $day: $closed scored, $made made")
        }
        val all = db.forecastDao().all().sortedWith(compareBy<ForecastEntity> { it.targetDay }.thenBy { it.id })
        db.close()

        val scored = all.filter { (it.status == ForecastStatus.HIT || it.status == ForecastStatus.MISS) && it.outcome != null }
        fun brier(rows: List<ForecastEntity>, p: (ForecastEntity) -> Double) =
            if (rows.isEmpty()) Double.NaN else rows.sumOf { (p(it) - it.outcome!!).let { d -> d * d } } / rows.size
        val brier = brier(scored) { it.probability }
        val baseline = brier(scored) { it.baseline ?: Forecasts.UNKNOWN_BASELINE }
        val skill = if (baseline > 0.0) 1 - brier / baseline else Double.NaN
        fun f(x: Double) = if (x.isNaN()) "n/a" else String.format(Locale.ROOT, "%.3f", x)

        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        val report = buildString {
            appendLine("# Surprise Loop eval: $label ($stamp)")
            appendLine()
            appendLine("model `$modelId`, $historyDays days of history, $forecastDays forecast nights ($answered answered)")
            appendLine()
            appendLine("- proposed ${proposed}, passed validation ${all.size}" + if (proposed > 0) " (${all.size * 100 / proposed}%)" else "")
            appendLine(
                "- scored ${scored.size} (hit ${scored.count { it.status == ForecastStatus.HIT }}, miss ${scored.count { it.status == ForecastStatus.MISS }}), " +
                    "abstained ${all.count { it.status == ForecastStatus.ABSTAINED }}, invalid ${all.count { it.status == ForecastStatus.INVALID }}, " +
                    "still open ${all.count { it.status == ForecastStatus.OPEN }}",
            )
            appendLine("- Brier ${f(brier)} vs habit baseline ${f(baseline)}: skill ${f(skill)} (above 0 beats \"same as usual\")")
            appendLine()
            appendLine("## Per area")
            ForecastAreas.ALL.forEach { area ->
                val rows = scored.filter { it.area == area }
                if (rows.isNotEmpty()) {
                    appendLine("- $area: n=${rows.size}, Brier ${f(brier(rows) { it.probability })}, baseline ${f(brier(rows) { it.baseline ?: Forecasts.UNKNOWN_BASELINE })}")
                }
            }
            appendLine()
            appendLine("## Nights")
            append(nightLog)
            appendLine()
            appendLine("## Forecasts")
            all.forEach { row ->
                appendLine(
                    "- ${row.targetDay} ${row.area} ${row.type} ${row.paramsJson} p=${f(row.probability)} base=${f(row.baseline ?: Double.NaN)} " +
                        "-> ${row.status}${row.evidenceNote?.let { " ($it)" }.orEmpty()}: ${row.statement}",
                )
            }
        }
        journal.dir.deleteRecursively()
        val dir = Paths.get("build/memory-eval").also { Files.createDirectories(it) }
        Files.writeString(dir.resolve("surprise-$label-$stamp.md"), report)
        println(report)
    }
}
