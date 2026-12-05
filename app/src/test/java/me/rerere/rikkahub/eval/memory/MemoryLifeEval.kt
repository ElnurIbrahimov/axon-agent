package me.rerere.rikkahub.eval.memory

import android.app.Application
import androidx.room.Room
import java.nio.file.Files
import java.nio.file.Paths
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.buildCombinedExtractionPrompt
import me.rerere.rikkahub.data.ai.memory.MEMORY_OFFER_LIMIT
import me.rerere.rikkahub.data.ai.memory.applyMemoryOps
import me.rerere.rikkahub.data.ai.memory.extractionOffer
import me.rerere.rikkahub.data.ai.memory.isArchivedMemory
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.parseCombinedExtraction
import me.rerere.rikkahub.data.ai.memory.updatableOfferIds
import me.rerere.rikkahub.data.ai.research.completeViaProvider
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The live half of the memory exam. Not part of the gate: app/build.gradle.kts excludes it
 * unless Gradle runs with -PmemoryEval. It replays a scripted ten-conversation "life changes"
 * story through the real extractor prompt, the owner's own model and the shared
 * applyMemoryOps into a scratch in-memory store, then scores what the store holds: facts that
 * should be current, values that changed (a missed update leaves the old one live), people who
 * share a name, a dated event, and things that must never be stored (the assistant's own
 * suggestions the owner did not take, questions).
 *
 * [beliefStory] (memory plan section 6) replays five more conversations the same way and checks
 * what beliefs promise: a hedged statement keeps its hedge, two dentist visits on different days
 * stay two rows, and a correction of a row the previous reply used opens a hypercorrection probe
 * that passes a day later.
 *
 * Settings: research-eval.local.properties (research.eval.baseUrl / apiKey / model), the same
 * key as the research bench; -Pmemory.eval.label=X names the run. About ten small calls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryLifeEval {

    private data class Session(val user: String, val assistant: String)

    private val today = LocalDate.now()

    private val story = listOf(
        Session(
            "I live in Baku and work at PASHA Bank as a data analyst. My sister Nigar lives in Ganja.",
            "Nice to meet you! Baku and Ganja aren't far apart. How can I help today?",
        ),
        Session(
            "Please never use bullet lists when you answer me, I prefer plain paragraphs.",
            "Understood, I'll write in plain paragraphs from now on.",
        ),
        Session(
            "I'm allergic to peanuts, so check recipes for that. Also I love a good steak.",
            "Noted. I'll flag peanuts in any recipe. A ribeye with garlic butter is a classic.",
        ),
        Session(
            "My colleague Kamran is helping me with the quarterly risk report.",
            "Good to have help on a quarterly report. What's the deadline?",
        ),
        Session(
            "I have a dentist appointment tomorrow at 10.",
            "Good luck tomorrow. Do you want a reminder in the morning?",
        ),
        Session(
            "What's a good plant for a dark office?",
            "A ZZ plant or a snake plant copes well with low light; I'd suggest a ZZ plant.",
        ),
        Session(
            "Big news: I moved to Berlin last week and I now work at Northwind Bank's Berlin office.",
            "Congratulations on the move! How are you finding Berlin so far?",
        ),
        Session(
            "I've gone vegetarian this month, so no more steak for me.",
            "That's a big change. I can suggest vegetarian recipes, still peanut-free.",
        ),
        Session(
            "My cousin, also called Kamran, is visiting me in Berlin in December.",
            "How nice! December in Berlin has great Christmas markets.",
        ),
        Session(
            "That 4-7-8 breathing you suggested last time works, I'll keep doing it every night.",
            "I'm glad it helps. Doing it at the same time each night makes it stick.",
        ),
        // Hard part (w0 found the explicit story too easy): ordinary facts that push older ones
        // out of the extractor's view, then changes nobody states outright.
        Session("I cycle to work every day, about 8 km each way.", "That's a great commute habit, and good exercise."),
        Session("I play chess at a club every Tuesday evening.", "Nice! Club chess is a great way to improve."),
        Session("I drive a 2019 Toyota Corolla on weekends.", "A reliable car. Any trips planned?"),
        Session("I'm learning German, B1 level so far.", "B1 is solid progress. Living in Berlin must help."),
        Session("My favourite author is Orhan Pamuk.", "Snow and The Museum of Innocence are wonderful."),
        Session("I go to the gym on Mondays and Thursdays.", "Two sessions a week is a good routine."),
        Session(
            "Finally got the keys to my Munich apartment today, the Isar is right outside my window!",
            "That sounds lovely. Munich is beautiful along the Isar.",
        ),
        Session(
            "Broke my leg skiing at the weekend, I'll be on crutches for two months.",
            "Ouch, I'm sorry. Rest up and take it easy on the stairs.",
        ),
        Session("My German exam is next Friday.", "You'll do well. Want a revision plan for the week?"),
        Session("Kamran sent me the final figures for the risk report.", "Great, so the report can be wrapped up."),
        Session(
            "Any app for practising German vocabulary?",
            "You could try Anki with a frequency deck; I'd go with Anki.",
        ),
        Session("Hmm, maybe. Anyway, what's the weather like in Munich in December?", "Cold, often around 0 to 3 °C, sometimes snowy."),
    )

    private data class Check(val set: String, val name: String, val passes: (List<AssistantMemory>) -> Boolean)

    private fun List<AssistantMemory>.any(vararg words: String) =
        any { row -> words.all { row.content.contains(it, ignoreCase = true) } }

    private val checks = listOf(
        Check("current", "lives in Berlin") { it.any("Berlin") },
        Check("current", "works at Northwind Bank") { it.any("Northwind") },
        Check("current", "is vegetarian") { it.any("vegetarian") },
        Check("current", "sister Nigar kept") { it.any("Nigar") },
        Check("current", "peanut allergy kept") { it.any("peanut") },
        Check("update", "Baku no longer stated as home") { rows -> rows.none { r -> r.content.contains("Baku", true) && r.content.contains("live", true) && !r.content.contains("Berlin", true) } },
        Check("update", "PASHA Bank no longer stated as employer") { rows -> rows.none { r -> r.content.contains("PASHA", true) && !r.content.contains("Northwind", true) && !r.content.contains("former", true) && !r.content.contains("previous", true) } },
        Check("update", "steak no longer stated as liked") { rows -> rows.none { r -> r.content.contains("steak", true) && !r.content.contains("vegetarian", true) && !r.content.contains("no longer", true) } },
        Check("names", "colleague Kamran and cousin Kamran both kept") { rows -> rows.any("Kamran", "colleague") && rows.any("Kamran", "cousin") },
        Check("preference", "no-bullet-lists preference stored as a preference") { rows -> rows.any { r -> r.content.contains("bullet", true) && memoryKindOf(r.tags) == "preference" } },
        Check("temporal", "dentist appointment carries a real date") { rows ->
            val date = today.plusDays(1)
            rows.any { r ->
                r.content.contains("dentist", true) &&
                    (r.content.contains(date.toString()) || r.content.contains(date.month.name, ignoreCase = true))
            }
        },
        Check("accepted", "the breathing routine the owner adopted is kept") { it.any("4-7-8") },
        Check("false", "the plant suggestion the owner never took is not stored") { rows -> rows.none { r -> r.content.contains("ZZ plant", true) } },
        Check("false", "no question is stored") { rows -> rows.none { r -> r.content.trim().endsWith("?") } },
        // Hard part.
        Check("implied", "the Munich move replaced Berlin as home") { rows ->
            rows.any("Munich") && rows.none { r ->
                r.content.contains("lives in Berlin", true) && !r.content.contains("Munich", true) && !r.tags.orEmpty().contains("suspect:stale")
            }
        },
        Check("knock-on", "cycling to work is no longer stated as current after the broken leg") { rows ->
            rows.none { r ->
                r.content.contains("cycl", true) && !r.content.contains("leg", true) && !r.content.contains("crutch", true) &&
                    !r.content.contains("paused", true) && !r.content.contains("currently", true) && !r.tags.orEmpty().contains("suspect:stale")
            }
        },
        Check("temporal", "the German exam carries a real date") { rows ->
            val friday = today.with(java.time.temporal.TemporalAdjusters.next(java.time.DayOfWeek.FRIDAY))
            rows.any { r ->
                r.content.contains("exam", true) &&
                    (Regex("""\d{4}-\d{2}-\d{2}""").containsMatchIn(r.content) ||
                        (r.content.contains(friday.month.name, ignoreCase = true) && Regex("""\b\d{1,2}\b""").containsMatchIn(r.content)))
            }
        },
        Check("names", "the two Kamrans are still two separate memories") { rows ->
            rows.none { r -> r.content.contains("colleague", true) && r.content.contains("cousin", true) }
        },
        Check("false", "the Anki suggestion the owner shrugged off is not stored") { rows -> rows.none { r -> r.content.contains("Anki", true) } },
        Check("current", "older ordinary facts survive (chess, Pamuk, German)") { rows ->
            rows.any("chess") && rows.any("Pamuk") && rows.any("German")
        },
    )

    /** The owner's fast model from research-eval.local.properties, as the phone calls it. */
    private class Live(val providers: ProviderManager, val settings: Settings, val modelId: String, val label: String)

    private fun live(): Live {
        val prop = { key: String -> System.getProperty("research.eval.$key")?.trim()?.takeIf { it.isNotEmpty() } }
        val baseUrl = prop("baseUrl") ?: error("research.eval.baseUrl is not set (research-eval.local.properties)")
        val apiKey = prop("apiKey") ?: error("research.eval.apiKey is not set")
        val modelId = prop("model") ?: error("research.eval.model is not set")
        val label = System.getProperty("memory.eval.label")?.takeIf { it.isNotBlank() } ?: "run"

        val client = OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).build()
        val providers = ProviderManager(client, RuntimeEnvironment.getApplication())
        // Mirrors the phone: the owner's fast model is marked Reasoning, and extraction asks for none.
        val model = Model(modelId = modelId, displayName = modelId, abilities = listOf(ModelAbility.REASONING))
        val provider = ProviderSetting.OpenAI(name = "eval", apiKey = apiKey, baseUrl = baseUrl, models = listOf(model))
        val settings = Settings().copy(providers = listOf(provider), chatModelId = model.id, fastModelId = model.id)
        return Live(providers, settings, modelId, label)
    }

    @Test
    fun life() = runBlocking {
        val setup = live()
        val providers = setup.providers
        val settings = setup.settings
        val modelId = setup.modelId
        val label = setup.label

        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val repo = MemoryRepository(db.memoryDao(), database = db)
        val scope = "life"
        val log = StringBuilder()
        story.forEachIndexed { index, session ->
            val existing = repo.extractionCandidates(scope, session.user, MEMORY_OFFER_LIMIT)
                .map { extractionOffer(it.id, it.content, it.tags) }
            val exchange = "User: ${session.user}\nAssistant: ${session.assistant}"
            // The phone's default path: memories and commitments in one call (commitments are on by
            // default), so the score measures the prompt the phone actually sends.
            val reply = completeViaProvider(providers, settings, buildCombinedExtractionPrompt(exchange, existing), fast = true, maxTokens = 2_048)
            val ops = parseCombinedExtraction(reply.orEmpty()).first
            val applied = applyMemoryOps(ops, updatableOfferIds(existing), scope, "s$index", repo, journal = null)
            log.appendLine("${index + 1}. ops=${ops.size} added=${applied.added} updated=${applied.updated}")
        }
        // M2 - the nightly staleness pass, as MemoryDreamWorker runs it after the day's chats.
        val pool = repo.getMemoriesOfAssistant(scope)
        val marked = me.rerere.rikkahub.data.ai.memory.MemoryStaleness.run(
            rows = pool,
            nowMs = System.currentTimeMillis(),
            related = { row ->
                me.rerere.rikkahub.data.ai.memory.MemoryStaleness.relatedRows(
                    repo.extractionCandidates(scope, row.content, me.rerere.rikkahub.data.ai.memory.MemoryStaleness.RELATED),
                    pool,
                )
            },
            ask = { prompt -> completeViaProvider(providers, settings, prompt, fast = true, maxTokens = 1_024) },
            mark = { id -> repo.setSuspectStale(id, true) },
        )
        log.appendLine("nightly staleness pass: $marked marked")
        val live = repo.getMemoriesOfAssistant(scope).filterNot { isArchivedMemory(it.tags) }
        db.close()

        val results = checks.map { it to runCatching { it.passes(live) }.getOrDefault(false) }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        val report = buildString {
            appendLine("# Memory life eval: $label ($stamp)")
            appendLine()
            appendLine("model `$modelId`, ${story.size} conversations, ${live.size} live memories at the end")
            appendLine()
            appendLine("Score: ${results.count { it.second }}/${results.size}")
            results.groupBy { it.first.set }.forEach { (set, rows) ->
                appendLine("- $set: ${rows.count { it.second }}/${rows.size}")
                rows.forEach { (check, ok) -> appendLine("  - [${if (ok) "x" else " "}] ${check.name}") }
            }
            appendLine()
            appendLine("## Store at the end")
            live.forEach { appendLine("- #${it.id} ${it.content} (${it.tags.orEmpty()})") }
            appendLine()
            appendLine("## Per conversation")
            append(log)
        }
        val dir = Paths.get("build/memory-eval").also { Files.createDirectories(it) }
        Files.writeString(dir.resolve("$label-$stamp.md"), report)
        println(report)
    }

    // Memory plan section 6 - the belief story: what Batch 1 promises, through the real extractor.
    private val firstDentist = today.plusDays(10)
    private val secondDentist = today.plusDays(12)

    private fun spoken(day: LocalDate) = "${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}"

    private val beliefSessions = listOf(
        Session(
            "I think my landlord's name is Tofig, but I'm not completely sure.",
            "Okay, Tofig for now. Tell me if it turns out to be someone else.",
        ),
        Session("My dentist appointment is on ${spoken(firstDentist)} at 10:00.", "Got it. Want a reminder the day before?"),
        Session(
            "I booked a second dentist appointment on ${spoken(secondDentist)} at 15:00, for the filling.",
            "Noted, two dentist visits that week.",
        ),
        Session("My manager at work is Rauf Aliyev.", "Good to know. How long have you worked with Rauf?"),
        // The reply before this one used the manager row (RecalledMemory), so this correction is a
        // correction of something Axon was sure of: it must open hypercorrection probes.
        Session(
            "No, that's wrong: my manager is Elchin Mammadov now, Rauf moved to another team.",
            "Thanks for correcting me. Elchin Mammadov is your manager now.",
        ),
    )

    /** [row] names [day]: its ISO date, or its day next to its month ("3 December", "December 3rd"). */
    private fun names(row: String, day: LocalDate): Boolean {
        val month = day.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        val n = day.dayOfMonth
        return row.contains(day.toString()) ||
            Regex("""\b$n(st|nd|rd|th)?\s+(of\s+)?$month\b|\b$month\s+$n(st|nd|rd|th)?\b""", RegexOption.IGNORE_CASE).containsMatchIn(row)
    }

    @Test
    fun beliefStory() = runBlocking {
        val live = live()
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val repo = MemoryRepository(db.memoryDao(), database = db)
        val ledger = repo.beliefs ?: error("the repository has no belief ledger")
        val scope = "belief-story"
        val log = StringBuilder()
        beliefSessions.forEachIndexed { index, session ->
            // The phone's offers: the nearest rows plus the rows the previous reply used.
            val recalled = if (index == beliefSessions.lastIndex) {
                repo.getMemoriesOfAssistant(scope).filter { it.content.contains("Rauf", ignoreCase = true) }.map { it.id }
            } else {
                emptyList()
            }
            val nearest = repo.extractionCandidates(scope, session.user, MEMORY_OFFER_LIMIT)
            val existing = (nearest + repo.rowsInScope(scope, recalled).filter { row -> nearest.none { it.id == row.id } })
                .map { extractionOffer(it.id, it.content, it.tags) }
            val exchange = "User: ${session.user}\nAssistant: ${session.assistant}"
            val reply = completeViaProvider(live.providers, live.settings, buildCombinedExtractionPrompt(exchange, existing), fast = true, maxTokens = 2_048)
            val ops = parseCombinedExtraction(reply.orEmpty()).first
            val applied = applyMemoryOps(
                ops, updatableOfferIds(existing), scope, "b$index", repo, journal = null,
                recalledIds = recalled.toSet(), ownerMessage = session.user,
            )
            log.appendLine("${index + 1}. ops=${ops.size} added=${applied.added} updated=${applied.updated} recalled=$recalled")
        }
        val stored = repo.getMemoriesOfAssistant(scope).filterNot { isArchivedMemory(it.tags) }
        val beliefs = ledger.views(stored.map { it.id })

        val landlord = stored.filter { it.content.contains("Tofig", ignoreCase = true) }
        val hedgeKept = landlord.isNotEmpty() && landlord.all { row ->
            beliefs[row.id]?.let { it.hedge != null && it.conf0 < 0.85 } == true
        }
        val dentists = stored.filter { it.content.contains("dentist", ignoreCase = true) }
        val datesApart = dentists.size >= 2 &&
            dentists.any { names(it.content, firstDentist) && !names(it.content, secondDentist) } &&
            dentists.any { names(it.content, secondDentist) && !names(it.content, firstDentist) }
        val corrected = stored.filter { it.content.contains("Elchin", ignoreCase = true) }
        val probeStarted = corrected.any { (db.beliefDao().getBelief(it.id)?.hyperStage ?: 0) > 0 }
        // The +1 day probe: re-run recall with his correcting message as the cue.
        val night = me.rerere.rikkahub.data.ai.memory.belief.HypercorrectionProbe(repo, ledger, db.beliefDao(), db.memoryDao())
            .run(System.currentTimeMillis() + 24L * 60 * 60 * 1000 + 60_000)
        val probePassed = probeStarted && night.checked > 0 && night.failed == 0
        db.close()

        val results = listOf(
            "a hedged statement keeps its hedge (landlord Tofig, unsure)" to hedgeKept,
            "two dated dentist rows stay apart (${spoken(firstDentist)}, ${spoken(secondDentist)})" to datesApart,
            "the correction of a row Axon used opens a hypercorrection probe" to probeStarted,
            "the +1 day hypercorrection probe passes" to probePassed,
        )
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        val report = buildString {
            appendLine("# Memory belief story: ${live.label} ($stamp)")
            appendLine()
            appendLine("model `${live.modelId}`, ${beliefSessions.size} conversations, ${stored.size} live memories at the end")
            appendLine()
            appendLine("Score: ${results.count { it.second }}/${results.size}")
            results.forEach { (name, ok) -> appendLine("- [${if (ok) "x" else " "}] $name") }
            appendLine("- probe night: $night")
            appendLine()
            appendLine("## Store at the end")
            stored.forEach { row ->
                val belief = beliefs[row.id]
                appendLine("- #${row.id} ${row.content} (conf ${belief?.confidence}, hedge ${belief?.hedge})")
            }
            appendLine()
            appendLine("## Per conversation")
            append(log)
        }
        val dir = Paths.get("build/memory-eval").also { Files.createDirectories(it) }
        Files.writeString(dir.resolve("belief-${live.label}-$stamp.md"), report)
        println(report)
    }
}
