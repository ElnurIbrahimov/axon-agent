package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** One source as the live card lists it. */
data class LiveSource(val title: String, val domain: String, val url: String, val read: Boolean)

/** One worker of a deep run's team: its focus area, what it is doing, and what it has so far. */
data class LiveWorker(
    val area: String,
    val state: String = SEARCHING,
    val found: Int = 0,
    val read: Int = 0,
    val facts: Int = 0,
) {
    companion object {
        const val SEARCHING = "searching"
        const val SCREENING = "screening"
        const val READING = "reading"
        const val DONE = "done"
    }
}

/**
 * What a running research run is doing, for the live card in the chat and the progress
 * notification: the step, its plan, how many sources it found and read, and the latest ones.
 * A background run used to show one line of small text inside a collapsed tool chip, so the
 * owner had no idea what was happening.
 */
data class ResearchProgress(
    val runId: String,
    val startedAtMs: Long,
    val stage: String = "starting",
    val subQuestions: List<String> = emptyList(),
    val found: Int = 0,
    val read: Int = 0,
    val unreadable: Int = 0,
    /** Newest last; at most [RECENT_SOURCES]. */
    val recent: List<LiveSource> = emptyList(),
    /** The team of a deep run, this round's workers; empty for a single-worker run. */
    val workers: List<LiveWorker> = emptyList(),
    /** Which round the team is on: 1 is the first pass over every area, then the lead's follow-ups. */
    val round: Int = 0,
    val facts: Int = 0,
    /** R9 - the answer as first written, shown while it is checked against the sources. */
    val draft: String? = null,
) {
    companion object {
        const val RECENT_SOURCES = 40
    }
}

/** R9 - characters of the draft answer the live card shows. */
internal const val DRAFT_PREVIEW_CHARS = 700

private val CITATION_TOKEN = Regex("\\s*\\[citation,[^\\]]*]\\([^)]*\\)")

/** R9 - a report's answer as plain text for the live card: its `## Answer` body, citations dropped, cut short. */
internal fun draftPreview(report: String): String? =
    answerOf(report.removePrefix(UNCHECKED_DRAFT_NOTE))
        .replace(CITATION_TOKEN, "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .takeIf { it.isNotEmpty() }
        ?.let { if (it.length > DRAFT_PREVIEW_CHARS) it.take(DRAFT_PREVIEW_CHARS).trimEnd() + "\u2026" else it }

/** What the engine reports as it goes; every field is optional. */
data class ResearchProgressUpdate(
    val subQuestions: List<String>? = null,
    /** Sources found so far (after dedupe), across every search round. */
    val found: Int? = null,
    /** Sources taken in so far, in order. */
    val sources: List<ResearchSource>? = null,
    val workers: List<LiveWorker>? = null,
    val round: Int? = null,
    /** Facts pulled from the pages so far. */
    val facts: Int? = null,
)

internal fun ResearchProgress.apply(update: ResearchProgressUpdate): ResearchProgress {
    var next = this
    update.subQuestions?.let { next = next.copy(subQuestions = it) }
    update.found?.let { next = next.copy(found = maxOf(next.found, it)) }
    update.sources?.let { sources ->
        val read = sources.count { it.wasRead() }
        next = next.copy(
            read = read,
            unreadable = sources.size - read,
            recent = sources.takeLast(ResearchProgress.RECENT_SOURCES).map {
                LiveSource(title = it.title, domain = it.domain, url = it.url, read = it.wasRead())
            },
        )
    }
    update.workers?.let { next = next.copy(workers = it) }
    update.round?.let { next = next.copy(round = it) }
    update.facts?.let { next = next.copy(facts = maxOf(next.facts, it)) }
    return next
}

/** Live progress of the research runs in this process, by run id. */
object ResearchLive {
    private val runs = MutableStateFlow<Map<String, ResearchProgress>>(emptyMap())

    fun observe(runId: String): Flow<ResearchProgress?> = runs.map { it[runId] }.distinctUntilChanged()

    fun current(runId: String): ResearchProgress? = runs.value[runId]

    /** Runs live in this process right now (the launch sweep leaves them alone). */
    fun liveRunIds(): Set<String> = runs.value.keys

    fun start(runId: String, startedAtMs: Long) {
        runs.update { it + (runId to ResearchProgress(runId = runId, startedAtMs = startedAtMs)) }
    }

    fun stage(runId: String, stage: String) {
        runs.update { all -> all[runId]?.let { all + (runId to it.copy(stage = stage)) } ?: all }
    }

    fun update(runId: String, update: ResearchProgressUpdate) {
        runs.update { all -> all[runId]?.let { all + (runId to it.apply(update)) } ?: all }
    }

    /** R9 - the report written so far; the card shows its answer while the checks run. */
    fun draft(runId: String, report: String) {
        val preview = draftPreview(report) ?: return
        runs.update { all -> all[runId]?.let { all + (runId to it.copy(draft = preview)) } ?: all }
    }

    fun finish(runId: String) {
        runs.update { it - runId }
    }
}
