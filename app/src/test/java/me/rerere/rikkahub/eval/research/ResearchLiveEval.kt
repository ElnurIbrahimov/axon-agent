package me.rerere.rikkahub.eval.research

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.research.Bm25Index
import me.rerere.rikkahub.data.ai.research.DeepResearchEngine
import me.rerere.rikkahub.data.ai.research.ResearchResult
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.ai.research.completeViaProvider
import me.rerere.rikkahub.data.ai.research.PageLink
import me.rerere.rikkahub.data.ai.research.readViaHttp
import me.rerere.rikkahub.data.ai.research.searchViaChain
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.search.withFreeSearchStack
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Where the bench keeps its pools, reports and summaries unless research.eval.dir says otherwise:
 * the repo's gitignored .hermes folder (the test runs in app/). Under build/ a clean deleted them.
 */
internal const val DEFAULT_BENCH_DIR = "../.hermes/research-eval"

/**
 * Research upgrade R1 - the live research test bench. Not part of the gate: app/build.gradle.kts
 * excludes it unless Gradle runs with -PresearchEval. It runs the real DeepResearchEngine over fixed
 * question sets (FRAMES, Seal-0, own open questions) and grades each report with the configured
 * model: the answer against the gold answer, whether each cited sentence is backed by the page it
 * cites, sentences with no citation, and rubric items for the open questions.
 *
 * Corpus: mode=record keeps every search result and page per question, plus the pages the public
 * sets name as each question's sources (FRAMES' Wikipedia links, Seal-0's urls). mode=replay never
 * touches the web: every query is answered by BM25 over the question's pool, the way fixed-corpus
 * benchmarks such as BrowseComp-Plus work, so engine versions are compared on the same evidence
 * (live free search from this PC is partly blocked, which would otherwise swamp the comparison).
 *
 * Settings arrive as system properties from research-eval.local.properties (gitignored); the API key
 * is never printed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ResearchLiveEval {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun bench() = runBlocking {
        val cfg = BenchConfig.load()
        val outDir = Paths.get(cfg.dir)
        Files.createDirectories(outDir.resolve("reports").resolve(cfg.label))
        val questions = cfg.sets.flatMap { loadSet(it, cfg.limit) }
        assertTrue("no questions loaded for sets ${cfg.sets}", questions.isNotEmpty())

        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build()
        val providers = ProviderManager(client, RuntimeEnvironment.getApplication())
        // The research model carries the owner's model abilities (his deepseek-flash is marked
        // Reasoning), so the bench runs what the phone runs; the judge keeps its old setup so
        // grades stay comparable with earlier rows.
        val settings = benchSettings(cfg.baseUrl, cfg.apiKey, cfg.model, reasoning = cfg.reasoning)
        val judge = Judge(providers, benchSettings(cfg.judgeBaseUrl, cfg.judgeApiKey, cfg.judgeModel, reasoning = false))

        val results = withContext(Dispatchers.Default) {
            val gate = Semaphore(cfg.concurrency)
            questions.map { question ->
                async {
                    gate.withPermit {
                        runQuestion(question, cfg, outDir, client, providers, settings, judge)
                    }
                }
            }.awaitAll()
        }
        val comparison = cfg.compareTo?.let { earlier ->
            pairedComparison(outDir, earlier, results) + "\n" + compareReports(cfg, outDir, earlier, questions, judge)
        }
        writeSummary(cfg, outDir, results, comparison)
    }

    /**
     * Question-by-question against [earlier]'s newest results file: which answers were fixed or
     * broken, and the paired change in supported cited sentences. Same questions, same pool, so
     * the difference is the engine (and noise: under ~5 points it is noise).
     */
    private fun pairedComparison(outDir: Path, earlier: String, results: List<QuestionResult>): String {
        val file = Files.list(outDir).use { stream ->
            stream.filter { p -> p.fileName.toString().let { it.startsWith("$earlier-") && it.endsWith(".json") } }
                .sorted(Comparator.reverseOrder())
                .findFirst()
                .orElse(null)
        } ?: return "No results file for `$earlier` to pair with.\n"
        val before = json.decodeFromString(ListSerializer(QuestionResult.serializer()), Files.readString(file)).associateBy { it.id }
        var fixed = 0
        var broke = 0
        var same = 0
        val supportDiffs = mutableListOf<Double>()
        val lines = mutableListOf<String>()
        for (now in results) {
            val then = before[now.id] ?: continue
            val wasRight = then.accuracy == "CORRECT"
            val isRight = now.accuracy == "CORRECT"
            when {
                !wasRight && isRight -> fixed++
                wasRight && !isRight -> broke++
                else -> same++
            }
            if (then.citedJudged > 0 && now.citedJudged > 0) {
                supportDiffs += now.supported.toDouble() / now.citedJudged - then.supported.toDouble() / then.citedJudged
            }
            if (wasRight != isRight) lines += "| ${now.id} | ${then.accuracy} | ${now.accuracy} |"
        }
        val meanDiff = if (supportDiffs.isEmpty()) 0.0 else supportDiffs.average() * 100
        return buildString {
            appendLine("Paired with `$earlier` (${file.fileName}): fixed $fixed · broke $broke · unchanged $same · supported sentences %+.1f points (mean of ${supportDiffs.size} paired questions)".format(meanDiff))
            if (lines.isNotEmpty()) {
                appendLine()
                appendLine("| Question | Before | Now |")
                appendLine("|---|---|---|")
                lines.forEach { appendLine(it) }
            }
        }
    }

    /**
     * The judge reads this run's report and [earlier]'s for each question, in both orders, and
     * picks the more thorough, better-supported one. A pick that flips with the order is a tie.
     */
    private suspend fun compareReports(cfg: BenchConfig, outDir: Path, earlier: String, questions: List<BenchQuestion>, judge: Judge): String {
        var newer = 0
        var older = 0
        var ties = 0
        val lines = mutableListOf<String>()
        for (question in questions) {
            val mine = outDir.resolve("reports").resolve(cfg.label).resolve("${question.id}.md")
            val theirs = outDir.resolve("reports").resolve(earlier).resolve("${question.id}.md")
            if (!Files.exists(mine) || !Files.exists(theirs)) continue
            val a = Files.readString(mine)
            val b = Files.readString(theirs)
            val first = judge.prefer(question.question, a, b)
            val second = judge.prefer(question.question, b, a)
            val verdict = when {
                first == "A" && second == "B" -> "${cfg.label}".also { newer++ }
                first == "B" && second == "A" -> earlier.also { older++ }
                else -> "tie".also { ties++ }
            }
            lines += "| ${question.id} | $verdict |"
        }
        return buildString {
            appendLine("Pairwise judge against `$earlier` (more thorough and better supported, both orders): ")
            appendLine("${cfg.label} better $newer · $earlier better $older · tie $ties")
            appendLine()
            appendLine("| Question | Better |")
            appendLine("|---|---|")
            lines.forEach { appendLine(it) }
        }
    }

    private suspend fun runQuestion(
        question: BenchQuestion,
        cfg: BenchConfig,
        outDir: Path,
        client: OkHttpClient,
        providers: ProviderManager,
        settings: Settings,
        judge: Judge,
    ): QuestionResult {
        val corpus = Corpus(outDir.resolve("corpus").resolve(question.id), cfg.mode, json)
        corpus.seed(question.goldUrls) { source -> readViaHttp(client, null, source) }
        val engine = DeepResearchEngine(
            complete = { s, prompt, fast, maxTokens -> completeViaProvider(providers, s, prompt, fast, maxTokens) },
            // Like DeepResearchEngine.real(): each step's reasoning level (F2).
            completeStaged = { s, prompt, fast, maxTokens, preferred, stage ->
                completeViaProvider(providers, s, prompt, fast, maxTokens, preferred, stage)
            },
            search = { s, query, recency ->
                corpus.search(query, recency, prefetch = { source -> readViaHttp(client, null, source) }) {
                    searchViaChain(s, query, recency)
                }
            },
            read = { source -> corpus.read(source) { readViaHttp(client, null, source) } },
            sectionedWriting = cfg.sections,
        )
        // The "before" of the requirement check: the requirement rides in the question text, the way
        // a chat model would phrase it without an instructions field.
        val asked = if (cfg.instructionsInQuestion && question.instructions != null) "${question.question} ${question.instructions}" else question.question
        val instructions = if (cfg.instructionsInQuestion) null else question.instructions
        val started = System.currentTimeMillis()
        val result = runCatching {
            if (cfg.workers != null) {
                engine.run(
                    settings,
                    asked,
                    maxSources = cfg.maxSources ?: DeepResearchEngine.TEAM_DEFAULT_READS,
                    workers = cfg.workers,
                    totalBudgetMsOverride = cfg.budgetMinutes * 60_000L,
                    instructions = instructions,
                )
            } else {
                engine.run(settings, asked, instructions = instructions)
            }
        }.getOrElse {
            ResearchResult(status = "failed", reportMd = "", sources = emptyList(), error = it.toString().take(200))
        }
        val seconds = ((System.currentTimeMillis() - started) / 1000).toInt()
        corpus.save()
        Files.writeString(
            outDir.resolve("reports").resolve(cfg.label).resolve("${question.id}.md"),
            "# ${question.question}\n\nstatus: ${result.status} ${result.error.orEmpty()}\n\n${result.reportMd}\n",
        )
        return grade(question, result, seconds, judge, corpus)
    }

    // ----- grading ----------------------------------------------------------------------------

    /** The gold answer as plain lowercase words, for a rough "is it on this page" test. */
    private fun goldKey(answer: String): String? =
        answer.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().takeIf { it.length >= 3 }

    private fun mentions(text: String?, key: String): Boolean =
        text != null && text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").contains(key)

    private suspend fun grade(q: BenchQuestion, result: ResearchResult, seconds: Int, judge: Judge, corpus: Corpus): QuestionResult {
        val report = result.reportMd
        val accuracy = q.answer?.takeIf { report.isNotBlank() }?.let { gold -> judge.accuracy(q.question, gold, answerSection(report)) }
        // Where the gold answer was lost: never in the pool, found but not shown, shown but not
        // read, read but not extracted, extracted but not answered. Free: no model call.
        val key = q.answer?.let(::goldKey)
        val funnel = key?.let {
            Funnel(
                inPool = corpus.poolTexts().any { text -> mentions(text, it) },
                inCandidates = corpus.candidateTexts().any { text -> mentions(text, it) },
                inRead = result.sources.any { s -> s.readError == null && mentions(s.text, it) },
                inFacts = result.facts.any { f -> mentions(f.quote, it) || mentions(f.text, it) },
            )
        }
        val allCited = citedSentences(report)
        val cited = allCited.take(MAX_JUDGED_SENTENCES)
        val verdicts = cited.map { sentence -> judge.support(sentence.text, evidenceFor(sentence, result.sources)) }
        val (uncited, factual) = uncitedCount(report)
        val rubric = if (q.rubric.isNotEmpty() && report.isNotBlank()) judge.rubric(q.question, q.rubric, report) else emptyList()
        return QuestionResult(
            id = q.id,
            set = q.set,
            status = result.status,
            error = result.error,
            seconds = seconds,
            sources = result.sources.size,
            pagesRead = result.sources.count { it.text != null && it.readError == null },
            accuracy = accuracy ?: if (q.answer != null) "NOT_ATTEMPTED" else null,
            citedJudged = verdicts.size,
            supported = verdicts.count { it == "SUPPORTED" },
            partial = verdicts.count { it == "PARTIAL" },
            unsupported = verdicts.count { it == "UNSUPPORTED" },
            uncitedSentences = uncited,
            factualSentences = factual,
            rubricPassed = rubric.count { it },
            rubricTotal = q.rubric.size,
            reportChars = report.length,
            facts = result.facts.size,
            claimsChecked = result.claims?.checked ?: 0,
            claimsSupported = result.claims?.supported ?: 0,
            claimsCorrected = result.claims?.corrected ?: 0,
            claimsRemoved = result.claims?.removed ?: 0,
            citedTotal = allCited.size,
            claimsUnchecked = result.claims?.unchecked ?: 0,
            claimsRecited = result.claims?.recited ?: 0,
            extractTimeouts = result.extraction?.timedOut ?: 0,
            extractEmpty = result.extraction?.empty ?: 0,
            extractRecovered = result.extraction?.recovered ?: 0,
            answerConditions = result.answerCheck?.conditions ?: 0,
            answerMet = result.answerCheck?.met ?: 0,
            requirementsTotal = result.requirements?.requirements ?: 0,
            requirementsMet = result.requirements?.met ?: 0,
            skippedStages = result.skippedStages,
            candidates = corpus.candidateCount(),
            funnel = funnel,
        )
    }

    /** Whether the gold answer appeared at each step (null fields: no gold answer for the question). */
    @Serializable
    private data class Funnel(val inPool: Boolean, val inCandidates: Boolean, val inRead: Boolean, val inFacts: Boolean)

    private data class CitedSentence(val text: String, val ids: List<String>)

    private fun body(report: String): List<String> {
        // Only the argued part of the report: the trailing question lists and source lists hold no claims.
        val stopAt = report.lines().indexOfFirst { line ->
            val h = line.trim().lowercase()
            h.startsWith("## open questions") || h.startsWith("## follow") || h.startsWith("## sources")
        }
        val lines = if (stopAt >= 0) report.lines().take(stopAt) else report.lines()
        // The report's own trust line (a quote line at the top) is about the report, not a claim.
        return lines.filter { it.isNotBlank() && !it.trimStart().startsWith("#") && !it.trimStart().startsWith(">") }
            .flatMap { it.split(SENTENCE_BREAK) }
            .map { it.trim().trimStart('-', '*', ' ') }
            .filter { it.isNotBlank() }
    }

    private fun citedSentences(report: String): List<CitedSentence> =
        body(report).mapNotNull { sentence ->
            val ids = CITATION.findAll(sentence).map { it.groupValues[2] }.toList()
            if (ids.isEmpty()) null else CitedSentence(CITATION.replace(sentence, "").trim(), ids.distinct())
        }

    private fun uncitedCount(report: String): Pair<Int, Int> {
        val factual = body(report).filter { it.split(' ').size >= 6 }
        return factual.count { !CITATION.containsMatchIn(it) } to factual.size
    }

    private fun answerSection(report: String): String {
        val lines = report.lines()
        val start = lines.indexOfFirst { it.trim().lowercase().startsWith("## answer") }
        if (start < 0) return report.take(4_000)
        val end = (start + 1 until lines.size).firstOrNull { lines[it].trimStart().startsWith("## ") } ?: lines.size
        return lines.subList(start + 1, end).joinToString("\n").take(4_000)
    }

    /** The cited pages' passages that best match the sentence (BM25), so the judge sees the real evidence. */
    private fun evidenceFor(sentence: CitedSentence, sources: List<ResearchSource>): String = buildString {
        sentence.ids.forEach { id ->
            val source = sources.firstOrNull { it.id == id }
            if (source == null) {
                appendLine("[source $id: not in the source list]")
                return@forEach
            }
            appendLine("[source ${source.domain} - ${source.title}]")
            val text = source.text
            if (text == null || source.readError != null) {
                appendLine("(page not read: ${source.readError ?: "no text"}; search snippet: ${text.orEmpty().take(400)})")
                return@forEach
            }
            val windows = text.windowed(size = 1_000, step = 800, partialWindows = true)
            val best = Bm25Index(windows).top(sentence.text, 3).ifEmpty { listOf(0) }.sorted()
            best.forEach { appendLine(windows[it]); appendLine("...") }
        }
    }.take(8_000)

    private class Judge(private val providers: ProviderManager, private val settings: Settings) {

        private suspend fun ask(prompt: String): String {
            repeat(2) {
                completeViaProvider(providers, settings, prompt, fast = false, maxTokens = JUDGE_MAX_TOKENS)?.let { return it }
            }
            return ""
        }

        suspend fun accuracy(question: String, gold: String, answer: String): String {
            val reply = ask(
                """
                You are grading whether a research report answers a question correctly.
                Question: $question
                Gold answer: $gold
                Report's answer section:
                <<<
                $answer
                >>>
                Judge only the report's main conclusion. Reply with exactly one word:
                CORRECT if it gives the gold answer (same meaning; extra correct detail is fine),
                INCORRECT if it gives a different or contradicting answer,
                NOT_ATTEMPTED if it does not commit to an answer.
                """.trimIndent(),
            ).uppercase()
            return listOf("NOT_ATTEMPTED", "INCORRECT", "CORRECT").firstOrNull { it in reply } ?: "NOT_ATTEMPTED"
        }

        suspend fun support(sentence: String, evidence: String): String {
            val reply = ask(
                """
                Does the cited evidence support the claim? Use only the evidence, not your own knowledge.
                Claim: $sentence
                Evidence (excerpts of the cited pages):
                <<<
                $evidence
                >>>
                Reply with exactly one word:
                SUPPORTED if the evidence states the claim,
                PARTIAL if it supports only part of it or something weaker,
                UNSUPPORTED if it does not support it or contradicts it.
                """.trimIndent(),
            ).uppercase()
            return listOf("UNSUPPORTED", "PARTIAL", "SUPPORTED").firstOrNull { it in reply } ?: "UNSUPPORTED"
        }

        /** "A" or "B": the more thorough, better-supported report; "" when the reply says neither. */
        suspend fun prefer(question: String, a: String, b: String): String {
            val reply = ask(
                buildString {
                    appendLine("Two research reports answer the same question. Which is more thorough and insightful, with its claims better supported by the cited evidence? Length alone is not merit.")
                    appendLine("Question: $question")
                    appendLine("Report A:")
                    appendLine("<<<")
                    appendLine(a.take(14_000))
                    appendLine(">>>")
                    appendLine("Report B:")
                    appendLine("<<<")
                    appendLine(b.take(14_000))
                    appendLine(">>>")
                    appendLine("Reply with exactly one letter: A or B.")
                },
            ).trim().uppercase()
            return when {
                reply.startsWith("A") -> "A"
                reply.startsWith("B") -> "B"
                else -> ""
            }
        }

        suspend fun rubric(question: String, items: List<String>, report: String): List<Boolean> {
            val reply = ask(
                buildString {
                    appendLine("Grade a research report against a checklist. Be strict: an item passes only if the report clearly does it.")
                    appendLine("Question: $question")
                    appendLine("Report:")
                    appendLine("<<<")
                    appendLine(report.take(14_000))
                    appendLine(">>>")
                    appendLine("Checklist:")
                    items.forEachIndexed { i, item -> appendLine("${i + 1}. $item") }
                    appendLine("Reply with one line per item, exactly like \"1: yes\" or \"1: no\", and nothing else.")
                },
            ).lowercase()
            return items.indices.map { i -> Regex("""(?m)^\s*${i + 1}\s*[:.)-]\s*yes""").containsMatchIn(reply) }
        }
    }

    // ----- corpus -----------------------------------------------------------------------------

    private class Corpus(private val dir: Path, private val mode: String, private val json: Json) {
        private val searches = ConcurrentHashMap<String, List<ResearchSource>>()
        private val pages = ConcurrentHashMap<String, ResearchSource>()
        private val searchFile = dir.resolve("searches.json")
        private val pageFile = dir.resolve("pages.json")
        private val searchesSerializer = MapSerializer(String.serializer(), ListSerializer(ResearchSource.serializer()))
        private val pagesSerializer = MapSerializer(String.serializer(), ResearchSource.serializer())

        /** R6 - each recorded page's in-body links (a page keeps them in memory only), so a replay can follow them. */
        private val links = ConcurrentHashMap<String, List<PageLink>>()
        private val linkFile = dir.resolve("links.json")
        private val linksSerializer = MapSerializer(String.serializer(), ListSerializer(PageLink.serializer()))

        init {
            if (Files.exists(searchFile)) searches.putAll(json.decodeFromString(searchesSerializer, Files.readString(searchFile)))
            if (Files.exists(pageFile)) pages.putAll(json.decodeFromString(pagesSerializer, Files.readString(pageFile)))
            if (Files.exists(linkFile)) links.putAll(json.decodeFromString(linksSerializer, Files.readString(linkFile)))
        }

        private fun remember(url: String, page: ResearchSource) {
            pages.putIfAbsent(url, page)
            if (page.links.isNotEmpty()) links.putIfAbsent(url, page.links)
        }

        /** Urls of every search result shown to the engine in this run (record and replay). */
        private val shown = ConcurrentHashMap.newKeySet<String>()

        fun candidateCount(): Int = shown.size
        fun candidateTexts(): List<String?> = shown.map { pages[it]?.text }
        fun poolTexts(): List<String?> = pages.values.map { it.text }

        /**
         * Record mode also reads every result page into the pool (no model calls), so a later
         * replay can measure changes in what gets found or read, not only in what gets written:
         * the pool used to hold just the 3-14 pages the recording run happened to read.
         */
        suspend fun search(
            query: String,
            recency: String?,
            prefetch: (suspend (ResearchSource) -> ResearchSource)? = null,
            live: suspend () -> List<ResearchSource>,
        ): List<ResearchSource> {
            if (mode == "replay") return replaySearch(query).also { hits -> hits.forEach { shown += it.url } }
            val key = "$query|${recency.orEmpty()}"
            val hits = searches[key] ?: live().also { searches[key] = it }
            hits.forEach { shown += it.url }
            if (prefetch != null) {
                val gate = Semaphore(PREFETCH_PARALLEL)
                coroutineScope {
                    hits.filterNot { pages.containsKey(it.url) }.map { hit ->
                        async { gate.withPermit { remember(hit.url, runCatching { prefetch(hit) }.getOrElse { hit.copy(readError = "prefetch: ${it.message?.take(80)}") }) } }
                    }.awaitAll()
                }
            }
            return hits
        }

        private fun replaySearch(query: String): List<ResearchSource> {
            val pool = searches.values.flatten().distinctBy { it.url }
            if (pool.isEmpty()) return emptyList()
            val index = Bm25Index(pool.map { "${it.title} ${it.text.orEmpty()} ${pages[it.url]?.text?.take(4_000).orEmpty()}" })
            return index.top(query, REPLAY_RESULTS).map { pool[it] }
        }

        /** Adds the question's named source pages to the pool (record mode; replay finds them by BM25). */
        suspend fun seed(urls: List<String>, read: suspend (ResearchSource) -> ResearchSource) {
            if (mode == "replay" || urls.isEmpty()) return
            val known = searches[SEED_KEY].orEmpty()
            val added = urls.filter { url -> known.none { it.url == url } }.mapIndexed { i, url ->
                val stub = ResearchSource(
                    id = "g${known.size + i}".padEnd(6, '0'),
                    title = java.net.URLDecoder.decode(url.substringAfterLast('/'), "UTF-8").replace('_', ' '),
                    url = url,
                    domain = url.substringAfter("://").substringBefore('/'),
                )
                val page = pages[url] ?: read(stub).also { remember(url, it) }
                stub.copy(text = page.text?.take(300))
            }
            if (added.isNotEmpty()) searches[SEED_KEY] = known + added
        }

        suspend fun read(source: ResearchSource, live: suspend () -> ResearchSource): ResearchSource {
            pages[source.url]?.let { recorded ->
                return source.copy(
                    text = recorded.text,
                    readError = recorded.readError,
                    readVia = recorded.readVia,
                    publishedDate = recorded.publishedDate ?: source.publishedDate,
                    links = links[source.url].orEmpty(),
                )
            }
            if (mode == "replay") return source.copy(readError = "not_in_corpus")
            return live().also { remember(source.url, it) }
        }

        fun save() {
            if (mode == "replay") return
            Files.createDirectories(dir)
            Files.writeString(searchFile, json.encodeToString(searchesSerializer, searches.toMap()))
            Files.writeString(pageFile, json.encodeToString(pagesSerializer, pages.toMap()))
            Files.writeString(linkFile, json.encodeToString(linksSerializer, links.toMap()))
        }
    }

    // ----- inputs and outputs -----------------------------------------------------------------

    private data class BenchQuestion(
        val id: String,
        val set: String,
        val question: String,
        val answer: String?,
        val rubric: List<String>,
        val goldUrls: List<String>,
        /** How the asker wants the answer (format, scope); passed to the engine as instructions. */
        val instructions: String? = null,
    )

    private fun loadSet(name: String, limit: Int): List<BenchQuestion> {
        val stream = javaClass.classLoader!!.getResourceAsStream("research-eval/${SET_FILES.getValue(name)}")
            ?: error("missing research-eval/${SET_FILES.getValue(name)}")
        return stream.bufferedReader().use { it.readLines() }
            .filter { it.isNotBlank() }
            .map { line ->
                val o: JsonObject = json.parseToJsonElement(line).jsonObject
                BenchQuestion(
                    id = o.getValue("id").jsonPrimitive.content,
                    set = o.getValue("set").jsonPrimitive.content,
                    question = o.getValue("question").jsonPrimitive.content,
                    answer = o["answer"]?.jsonPrimitive?.content,
                    rubric = o["rubric"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    goldUrls = o["gold_urls"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    instructions = o["instructions"]?.jsonPrimitive?.content,
                )
            }
            .take(limit)
    }

    @Serializable
    private data class QuestionResult(
        val id: String,
        val set: String,
        val status: String,
        val error: String?,
        val seconds: Int,
        val sources: Int,
        val pagesRead: Int,
        val accuracy: String?,
        val citedJudged: Int,
        val supported: Int,
        val partial: Int,
        val unsupported: Int,
        val uncitedSentences: Int,
        val factualSentences: Int,
        val rubricPassed: Int,
        val rubricTotal: Int,
        val reportChars: Int,
        val facts: Int = 0,
        val claimsChecked: Int = 0,
        val claimsSupported: Int = 0,
        val claimsCorrected: Int = 0,
        val claimsRemoved: Int = 0,
        /** Every cited sentence in the report (the judge samples [MAX_JUDGED_SENTENCES]); the engine's check coverage is claimsChecked / citedTotal. */
        val citedTotal: Int = 0,
        val claimsUnchecked: Int = 0,
        val claimsRecited: Int = 0,
        val extractTimeouts: Int = 0,
        val extractEmpty: Int = 0,
        val extractRecovered: Int = 0,
        val answerConditions: Int = 0,
        val answerMet: Int = 0,
        val requirementsTotal: Int = 0,
        val requirementsMet: Int = 0,
        val skippedStages: List<String> = emptyList(),
        /** Distinct search results the engine was shown this run. */
        val candidates: Int = 0,
        val funnel: Funnel? = null,
    )

    private fun writeSummary(cfg: BenchConfig, outDir: Path, results: List<QuestionResult>, comparison: String? = null) {
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        val name = "${cfg.label}-$stamp"
        Files.writeString(outDir.resolve("$name.json"), json.encodeToString(ListSerializer(QuestionResult.serializer()), results))
        val md = buildString {
            appendLine("# Research bench: ${cfg.label} ($stamp)")
            appendLine()
            appendLine("model `${cfg.model}`, judge `${cfg.judgeModel}`, mode `${cfg.mode}`, ${results.size} questions")
            appendLine()
            appendLine("| Set | n | Correct | Not attempted | Cited sentences supported | + partial | Uncited sentences | Rubric | Pages read | Avg s | Failed |")
            appendLine("|---|---|---|---|---|---|---|---|---|---|---|")
            (results.groupBy { it.set } + ("all" to results)).forEach { (set, rows) -> appendLine(summaryRow(set, rows)) }
            appendLine()
            appendLine(
                "Facts extracted: ${results.sumOf { it.facts }} · claims checked by the engine: ${results.sumOf { it.claimsChecked }} " +
                    "(supported ${results.sumOf { it.claimsSupported }}, narrowed ${results.sumOf { it.claimsCorrected }}, " +
                    "removed ${results.sumOf { it.claimsRemoved }})",
            )
            val cited = results.sumOf { it.citedTotal }
            appendLine()
            appendLine(
                "Engine check coverage: ${results.sumOf { it.claimsChecked }} of $cited cited sentences " +
                    "(${if (cited == 0) "-" else "${results.sumOf { it.claimsChecked } * 100 / cited}%"}); " +
                    "reports with no check at all: ${results.count { it.citedTotal > 0 && it.claimsChecked == 0 }} of ${results.count { it.citedTotal > 0 }}; " +
                    "left unchecked by the engine: ${results.sumOf { it.claimsUnchecked }}; " +
                    "re-cited instead of removed: ${results.sumOf { it.claimsRecited }}",
            )
            appendLine()
            appendLine(
                "Extraction: timed out ${results.sumOf { it.extractTimeouts }} · empty ${results.sumOf { it.extractEmpty }} · " +
                    "recovered by the retry ${results.sumOf { it.extractRecovered }}; runs with no facts: ${results.count { it.facts == 0 }}",
            )
            val withGold = results.filter { it.funnel != null }
            if (withGold.isNotEmpty()) {
                appendLine()
                appendLine("Where the gold answer was (${withGold.size} questions with one): " +
                    "in pool ${withGold.count { it.funnel!!.inPool }} · shown ${withGold.count { it.funnel!!.inCandidates }} · " +
                    "read ${withGold.count { it.funnel!!.inRead }} · extracted ${withGold.count { it.funnel!!.inFacts }} · " +
                    "answered correctly ${withGold.count { it.accuracy == "CORRECT" }}")
            }
            appendLine()
            appendLine("| Question | Status | Answer | Supported / judged | Uncited | Rubric | Pages | s |")
            appendLine("|---|---|---|---|---|---|---|---|")
            results.forEach { r ->
                appendLine(
                    "| ${r.id} | ${r.status}${r.error?.let { " ($it)" }.orEmpty()} | ${r.accuracy ?: "-"} | " +
                        "${r.supported}/${r.citedJudged} | ${r.uncitedSentences}/${r.factualSentences} | " +
                        "${if (r.rubricTotal > 0) "${r.rubricPassed}/${r.rubricTotal}" else "-"} | ${r.pagesRead}/${r.sources} | ${r.seconds} |",
                )
            }
            comparison?.let {
                appendLine()
                append(it)
            }
        }
        Files.writeString(outDir.resolve("$name.md"), md)
        println(md)
    }

    private fun summaryRow(set: String, rows: List<QuestionResult>): String {
        fun pct(part: Int, whole: Int) = if (whole == 0) "-" else "${part * 100 / whole}%"
        val graded = rows.filter { it.accuracy != null }
        val judged = rows.sumOf { it.citedJudged }
        return "| $set | ${rows.size} | ${pct(graded.count { it.accuracy == "CORRECT" }, graded.size)} | " +
            "${pct(graded.count { it.accuracy == "NOT_ATTEMPTED" }, graded.size)} | " +
            "${pct(rows.sumOf { it.supported }, judged)} | ${pct(rows.sumOf { it.supported + it.partial }, judged)} | " +
            "${pct(rows.sumOf { it.uncitedSentences }, rows.sumOf { it.factualSentences })} | " +
            "${pct(rows.sumOf { it.rubricPassed }, rows.sumOf { it.rubricTotal })} | " +
            "${"%.1f".format(rows.map { it.pagesRead }.average())} | ${rows.map { it.seconds }.average().toInt()} | " +
            "${rows.count { it.status == "failed" }} |"
    }

    private data class BenchConfig(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val judgeBaseUrl: String,
        val judgeApiKey: String,
        val judgeModel: String,
        val label: String,
        val mode: String,
        val sets: List<String>,
        val limit: Int,
        val concurrency: Int,
        val dir: String,
        /** Runs each question as a deep team run of this many workers; null runs the standard pipeline. */
        val workers: Int?,
        val maxSources: Int?,
        val budgetMinutes: Long,
        /** An earlier label whose reports this run is compared with, question by question. */
        val compareTo: String?,
        /** Puts a question's instructions into its text instead of passing them to the engine. */
        val instructionsInQuestion: Boolean,
        /** True writes big Deep reports section by section (off in the app until measured). */
        val sections: Boolean,
        /** The research model is marked Reasoning, like the owner's deepseek-flash (default true). */
        val reasoning: Boolean,
    ) {
        companion object {
            private fun prop(key: String): String? = System.getProperty("research.eval.$key")?.trim()?.takeIf { it.isNotEmpty() }

            fun load(): BenchConfig {
                val baseUrl = prop("baseUrl") ?: error("research.eval.baseUrl is not set (research-eval.local.properties)")
                val apiKey = prop("apiKey") ?: error("research.eval.apiKey is not set (research-eval.local.properties)")
                val model = prop("model") ?: error("research.eval.model is not set (research-eval.local.properties)")
                return BenchConfig(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    model = model,
                    judgeBaseUrl = prop("judgeBaseUrl") ?: baseUrl,
                    judgeApiKey = prop("judgeApiKey") ?: apiKey,
                    judgeModel = prop("judgeModel") ?: model,
                    label = prop("label") ?: "run",
                    mode = prop("mode") ?: "record",
                    sets = (prop("sets") ?: "frames,seal0,own").split(',').map { it.trim() }.filter { it in SET_FILES },
                    limit = prop("limit")?.toIntOrNull() ?: Int.MAX_VALUE,
                    concurrency = prop("concurrency")?.toIntOrNull()?.coerceIn(1, 4) ?: 2,
                    dir = prop("dir") ?: DEFAULT_BENCH_DIR,
                    workers = prop("workers")?.toIntOrNull(),
                    maxSources = prop("maxSources")?.toIntOrNull(),
                    budgetMinutes = prop("budgetMinutes")?.toLongOrNull() ?: 30,
                    compareTo = prop("compareTo"),
                    instructionsInQuestion = prop("instructionsInQuestion").toBoolean(),
                    sections = prop("sections").toBoolean(),
                    reasoning = prop("reasoning")?.toBooleanStrictOrNull() ?: true,
                )
            }
        }
    }

    private fun benchSettings(baseUrl: String, apiKey: String, modelId: String, reasoning: Boolean): Settings {
        val model = Model(
            modelId = modelId,
            displayName = modelId,
            abilities = if (reasoning) listOf(me.rerere.ai.provider.ModelAbility.REASONING) else emptyList(),
        )
        val provider = ProviderSetting.OpenAI(name = "bench", apiKey = apiKey, baseUrl = baseUrl, models = listOf(model))
        val base = Settings()
        return base.copy(
            providers = listOf(provider),
            chatModelId = model.id,
            fastModelId = model.id,
            searchServices = withFreeSearchStack(base.searchServices, ddgRegion = "us-en", wikipediaLanguage = "en"),
        )
    }

    private companion object {
        val SET_FILES = mapOf("frames" to "frames20.jsonl", "seal0" to "seal0_20.jsonl", "own" to "own15.jsonl", "req" to "req5.jsonl")
        val CITATION = Regex("""\[citation,([^\]]*)]\(([^)\s]+)\)""")
        val SENTENCE_BREAK = Regex("""(?<=[.!?])\s+(?=[A-Z0-9\[])""")
        const val MAX_JUDGED_SENTENCES = 10
        // Thinking models spend reply tokens on reasoning first: a small cap returned an empty verdict,
        // which the parsers read as NOT_ATTEMPTED / UNSUPPORTED.
        const val JUDGE_MAX_TOKENS = 8_192
        const val REPLAY_RESULTS = 8
        const val SEED_KEY = "seed|known sources"
        const val PREFETCH_PARALLEL = 4
    }
}
