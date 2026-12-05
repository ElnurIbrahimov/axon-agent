package me.rerere.rikkahub.workflow.trigger

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.common.http.await
import me.rerere.rikkahub.data.ai.net.ReaderAgent
import me.rerere.rikkahub.workflow.execution.asText
import me.rerere.rikkahub.workflow.execution.modelOutput
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val TAG = "WebWatch"
private const val MAX_PAGE_BYTES = 2L * 1024 * 1024
private const val MAX_TEXT_CHARS = 20_000

/**
 * Phase 3 - the readable text of a page or feed. A feed (RSS/Atom) becomes one line per item
 * (title and link), so a new post is one new line; a page becomes its visible text, one line
 * per block. Pure (Jsoup only).
 */
fun watchedText(body: String, contentType: String?): String {
    val trimmed = body.trimStart()
    val isFeed = contentType?.contains("xml") == true || trimmed.startsWith("<?xml") || trimmed.startsWith("<rss") || trimmed.startsWith("<feed")
    val lines = if (isFeed) {
        val doc = Jsoup.parse(body, "", Parser.xmlParser())
        doc.select("item, entry").map { item ->
            val title = item.selectFirst("title")?.text().orEmpty()
            val link = item.selectFirst("link")?.let { it.attr("href").ifBlank { it.text() } }.orEmpty()
            "$title $link".trim()
        }
    } else {
        val doc = Jsoup.parse(body)
        doc.select("script, style, noscript, svg, nav, footer").remove()
        doc.body()?.select("h1, h2, h3, h4, p, li, td, th, span, a, div")
            ?.filter { it.ownText().isNotBlank() }
            ?.map { it.ownText().trim() }
            .orEmpty()
    }
    return lines.map { it.replace(Regex("\\s+"), " ") }.filter { it.isNotBlank() }.distinct()
        .joinToString("\n").take(MAX_TEXT_CHARS)
}

/** Lines in [now] that were not in [before]: the new content, in page order. */
fun addedLines(before: String, now: String, limit: Int = 40): List<String> {
    val seen = before.lines().toHashSet()
    return now.lines().filter { it.isNotBlank() && it !in seen }.take(limit)
}

internal fun buildWatchJudgePrompt(url: String, instruction: String, added: List<String>): String = buildString {
    appendLine("A page the owner watches has changed. Decide whether the change matters to them.")
    appendLine()
    appendLine("PAGE: $url")
    appendLine("WHAT THEY WANT TO KNOW: $instruction")
    appendLine()
    appendLine("NEW OR CHANGED TEXT:")
    added.forEach { appendLine("- ${it.take(300)}") }
    appendLine()
    append("""Answer with a single JSON object only: {"matters": true or false, "summary": "one or two sentences on what changed"}""")
}

private fun sha(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

private val DECLARED_CHARSET = Regex("""(?:charset|encoding)\s*=\s*["']?([A-Za-z0-9._:-]+)""", RegexOption.IGNORE_CASE)

/**
 * The page's bytes as text in the page's own charset: the Content-Type header's, else the one a
 * `<meta charset>` or `<?xml encoding?>` declares near the top, else UTF-8. Older .az and .ru
 * pages are often windows-1251, which plain UTF-8 decoding garbles for the judge.
 */
internal fun decodePage(bytes: ByteArray, contentType: String?): String {
    val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
    val charset = contentType?.toMediaTypeOrNull()?.charset()
        ?: DECLARED_CHARSET.find(head)?.groupValues?.get(1)?.let { name ->
            try {
                java.nio.charset.Charset.forName(name)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "unknown page charset $name", e)
                null
            }
        }
    return String(bytes, charset ?: Charsets.UTF_8)
}

/** Failed checks in a row before a watcher reports it once; quiet after that until a check works. */
internal const val WATCH_FAILURE_REPORT_AT = 3

internal fun shouldReportWatchFailure(streak: Int): Boolean = streak == WATCH_FAILURE_REPORT_AT

/** Model calls a page watcher may make a day to weigh a change. */
internal const val JUDGE_PER_DAY = 24

/** How many judge calls a watcher made on [day]. */
internal data class JudgeDay(val day: String, val count: Int)

/** The count after one more judge call on [today], or null when today's calls are used up. */
internal fun nextJudge(current: JudgeDay?, today: String): JudgeDay? = when {
    current == null || current.day != today -> JudgeDay(today, 1)
    current.count < JUDGE_PER_DAY -> current.copy(count = current.count + 1)
    else -> null
}

/** A page that answered but cannot be watched (an error status, or too big). */
private class WatchFetchException(reason: String) : java.io.IOException(reason)

/** Last seen text per watching workflow, and its streak of failed checks. */
internal class WebWatchStore(context: Context) {
    private val prefs = context.getSharedPreferences("workflow_web_watch", Context.MODE_PRIVATE)
    fun text(id: String): String? = prefs.getString("text_$id", null)
    fun hash(id: String): String? = prefs.getString("hash_$id", null)
    fun save(id: String, text: String) = prefs.edit {
        putString("text_$id", text)
        putString("hash_$id", sha(text))
    }
    fun failures(id: String): Int = prefs.getInt("fail_$id", 0)

    /** Counts one more failed check and returns the streak. */
    fun failed(id: String): Int {
        val streak = failures(id) + 1
        prefs.edit { putInt("fail_$id", streak) }
        return streak
    }
    fun checkedOk(id: String) = prefs.edit { remove("fail_$id") }

    /** Takes one of today's [JUDGE_PER_DAY] judge calls; false when they are used up. */
    fun takeJudge(id: String, today: String): Boolean {
        val current = prefs.getString("judge_day_$id", null)?.let { JudgeDay(it, prefs.getInt("judge_n_$id", 0)) }
        val next = nextJudge(current, today) ?: return false
        prefs.edit {
            putString("judge_day_$id", next.day)
            putInt("judge_n_$id", next.count)
        }
        return true
    }

    fun forget(id: String) = prefs.edit {
        remove("text_$id")
        remove("hash_$id")
        remove("fail_$id")
        remove("judge_day_$id")
        remove("judge_n_$id")
    }
}

/** Arms one periodic check per watching workflow (WorkManager's floor is 15 minutes). */
internal class WebWatchTriggerFamily(
    private val context: Context,
    @Suppress("unused") private val scope: CoroutineScope,
) : WorkflowTriggerFamily {
    @Volatile private var lastSnapshot: Map<String, WorkflowDefinition> = emptyMap()

    override val name = "web_watch"

    override fun handles(spec: TriggerSpec): Boolean = spec is TriggerSpec.WebWatch

    override suspend fun sync(matching: List<WorkflowDefinition>, callback: TriggerFireCallback) {
        val current = matching.associateBy { it.id }
        for (id in lastSnapshot.keys - current.keys) {
            WorkManager.getInstance(context).cancelUniqueWork(workName(id))
            WebWatchStore(context).forget(id)
        }
        for ((id, wf) in current) {
            if (lastSnapshot[id]?.trigger == wf.trigger) continue
            val every = ((wf.trigger as TriggerSpec.WebWatch).everyMinutes).coerceIn(15, 24 * 60).toLong()
            val request = PeriodicWorkRequestBuilder<WorkflowWebWatchWorker>(every, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_WORKFLOW_ID to id))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(workName(id), ExistingPeriodicWorkPolicy.UPDATE, request)
        }
        lastSnapshot = current
    }

    override suspend fun shutdown() {
        for (id in lastSnapshot.keys) WorkManager.getInstance(context).cancelUniqueWork(workName(id))
        lastSnapshot = emptyMap()
    }

    companion object {
        const val KEY_WORKFLOW_ID = "workflow_id"
        fun workName(id: String) = "workflow_web_watch_$id"
    }
}

/**
 * What a check does with a change ([added] lines, the page now [text]): weighs it against the
 * owner's instruction with [judge] (no instruction: any change matters) and fires the workflow
 * when it matters. The page is saved as seen only once the change is dealt with.
 */
internal suspend fun weighWatchChange(
    id: String,
    spec: TriggerSpec.WebWatch,
    text: String,
    added: List<String>,
    store: WebWatchStore,
    engine: me.rerere.rikkahub.workflow.execution.WorkflowEngine,
    judge: suspend (String) -> String?,
    today: String,
) {
    val (matters, summary) = if (spec.instruction.isBlank()) {
        true to added.take(3).joinToString("; ")
    } else {
        // The model is asked only when a fire could run, and at most JUDGE_PER_DAY times a
        // day: a page that changes on every check otherwise cost a call each time.
        // A pause or quiet hours would hold the fire back: the change stays news, weighed once a
        // fire can run (the order a fire's own gates take).
        if (engine.heldBack()) {
            store.checkedOk(id)
            return
        }
        // A cap or a cooldown would settle the fire: the change is recorded as seen.
        if (engine.capOrCooldownHolds(id)) {
            store.save(id, text)
            store.checkedOk(id)
            return
        }
        // Today's judge calls are used up: the change stays news, and the whole diff since the
        // last saved page is weighed by the next check that has a call left.
        if (!store.takeJudge(id, today)) {
            store.checkedOk(id)
            return
        }
        // No answer (no model, a failed call): the next check asks again, and a streak of
        // them is reported like any other failed check.
        val answer = judge(buildWatchJudgePrompt(spec.url, spec.instruction, added))
            ?: return failedWatchCheck(id, store, engine, "web_watch_no_judge: the page changed but no model answered whether it matters")
        val verdict = modelOutput(answer)
        (asText(verdict["matters"]).equals("true", ignoreCase = true)) to asText(verdict["summary"])
    }
    store.checkedOk(id)
    if (!matters) {
        store.save(id, text)
        return
    }
    val outcome = engine.fire(
        id,
        trigger = buildJsonObject {
            put("url", spec.url)
            put("summary", summary)
            put("added", JsonArray(added.map { JsonPrimitive(it) }))
        },
    )
    // A pause or quiet hours hold the change back: it is still news afterwards. Anything
    // else (a run, a cap, a cooldown) settles it.
    val heldBack = outcome.status == me.rerere.rikkahub.workflow.model.WorkflowRunStatus.SKIPPED_PAUSED ||
        outcome.status == me.rerere.rikkahub.workflow.model.WorkflowRunStatus.SKIPPED_QUIET
    if (!heldBack) store.save(id, text)
}

/**
 * A check that could not read the page or weigh its change. The streak is kept, and when it
 * reaches [WATCH_FAILURE_REPORT_AT] the watcher records one FAILED run (history, Run center,
 * failure notification); a working check starts the count again.
 */
internal suspend fun failedWatchCheck(
    id: String,
    store: WebWatchStore,
    engine: me.rerere.rikkahub.workflow.execution.WorkflowEngine,
    reason: String,
) {
    val streak = store.failed(id)
    if (shouldReportWatchFailure(streak)) {
        engine.recordTriggerFailure(id, "$reason ($streak checks in a row)")
    }
}

/**
 * One check: fetch, compare with the last seen text, and when there is new text ask the fast
 * model whether it matters for the owner's instruction (no instruction: any change matters).
 * A change that matters fires the workflow with {{trigger.summary}}, {{trigger.added}},
 * {{trigger.url}}. The first check only records the page.
 */
class WorkflowWebWatchWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params), KoinComponent {
    private val repository: me.rerere.rikkahub.workflow.repository.WorkflowRepository by inject()
    private val engine: me.rerere.rikkahub.workflow.execution.WorkflowEngine by inject()
    private val client: OkHttpClient by inject()
    private val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore by inject()
    private val providerManager: me.rerere.ai.provider.ProviderManager by inject()

    override suspend fun doWork(): Result {
        val id = inputData.getString(WebWatchTriggerFamily.KEY_WORKFLOW_ID) ?: return Result.success()
        val def = repository.getById(id)?.definition?.takeIf { it.enabled } ?: return Result.success()
        val spec = def.trigger as? TriggerSpec.WebWatch ?: return Result.success()
        val store = WebWatchStore(applicationContext)
        val text = try {
            fetch(spec.url)
        } catch (e: java.io.IOException) {
            Log.w(TAG, "fetch failed for workflow $id", e)
            return failedCheck(id, store, "web_watch_unreadable: ${e.message ?: e::class.java.simpleName}")
        }
        val previous = store.text(id)
        if (previous == null) {
            store.save(id, text)
            store.checkedOk(id)
            return Result.success()
        }
        if (store.hash(id) == sha(text)) {
            store.checkedOk(id)
            return Result.success()
        }
        // The page is marked seen only once the change is dealt with: saved first, a change the
        // judge could not weigh, or one a pause held back, was never reported.
        val added = addedLines(previous, text)
        if (added.isEmpty()) {
            store.save(id, text)
            store.checkedOk(id)
            return Result.success()
        }

        weighWatchChange(
            id, spec, text, added, store, engine,
            judge = me.rerere.rikkahub.data.forge.SkillEvaluator.judgeWith(settingsStore, providerManager),
            today = java.time.LocalDate.now().toString(),
        )
        return Result.success()
    }

    private suspend fun failedCheck(id: String, store: WebWatchStore, reason: String): Result {
        failedWatchCheck(id, store, engine, reason)
        return Result.success()
    }

    private suspend fun fetch(url: String): String {
        val request = Request.Builder().url(url).header("User-Agent", ReaderAgent.DEFAULT).get().build()
        return client.newCall(request).await().use { response ->
            if (!response.isSuccessful) throw WatchFetchException("HTTP ${response.code}")
            if (response.body.contentLength() > MAX_PAGE_BYTES) throw WatchFetchException("page_too_large: over 2 MB")
            val bytes = response.body.source().let { source ->
                source.request(MAX_PAGE_BYTES)
                source.buffer.readByteArray(minOf(source.buffer.size, MAX_PAGE_BYTES))
            }
            val contentType = response.header("Content-Type")
            watchedText(decodePage(bytes, contentType), contentType)
        }
    }
}
