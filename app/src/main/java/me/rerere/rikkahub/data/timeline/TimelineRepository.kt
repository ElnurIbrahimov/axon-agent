package me.rerere.rikkahub.data.timeline

import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.agentrun.AgentRunDao
import me.rerere.rikkahub.data.db.dao.ArtifactDAO
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.dao.ResearchRunDao
import me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao

/** Read-only port: pull the most recent [limit] items for one timeline source. */
fun interface TimelineSource {
    suspend fun recent(limit: Int): List<TimelineEvent>
}

/**
 * SOTA plan 1.1 - the Life Timeline substrate: merges every source's recent items into
 * one reverse-chronological stream. A failing source degrades to empty (the others still
 * render); no new storage, no migration.
 */
/**
 * The sources the timeline merges. A named holder rather than a bare `List` so the Koin graph
 * check can see the type: an erased `List` parameter cannot be verified and used to stop
 * that check before it reached the rest of the graph.
 */
class TimelineSourceList(val all: List<TimelineSource>)

class TimelineRepository(private val sources: TimelineSourceList) {

    suspend fun recent(limitPerSource: Int = DEFAULT_PER_SOURCE): List<TimelineEvent> =
        sources.all
            .flatMap { source -> runCatching { source.recent(limitPerSource) }.getOrDefault(emptyList()) }
            .sortedByDescending { it.timestampMs }

    companion object {
        const val DEFAULT_PER_SOURCE = 20
    }
}

/** DAO adapters; each maps one store's rows into [TimelineEvent]s. */
object TimelineSources {

    fun conversations(dao: ConversationDAO): TimelineSource = TimelineSource { limit ->
        dao.recentAll(limit).filter { !me.rerere.rikkahub.data.lock.LockedChats.isLocked(it.id) }.map { row ->
            TimelineEvent(
                id = "chat:${row.id}",
                kind = TimelineKind.CHAT,
                title = row.title.ifBlank { "(untitled)" },
                snippet = "",
                timestampMs = row.updateAt,
                target = TimelineTarget.Chat(row.id),
            )
        }
    }

    fun memories(dao: MemoryDAO): TimelineSource = TimelineSource { limit ->
        dao.recentAll(limit).map { row ->
            TimelineEvent(
                id = "memory:${row.id}",
                kind = TimelineKind.MEMORY,
                title = TimelineEvent.snippetOf(row.content, 80),
                snippet = "",
                timestampMs = row.updatedAt ?: row.createdAt ?: 0L,
                target = TimelineTarget.Memory,
            )
        }
    }

    fun artifacts(dao: ArtifactDAO): TimelineSource = TimelineSource { limit ->
        // Heads-only PROJECTION (no content blobs) already sorted
        // pinned/updated; the old listAll() loaded every revision's full content into
        // memory just to sort + take(limit).
        dao.listHeadsSummaries().first()
            .take(limit)
            .map { row ->
                TimelineEvent(
                    id = "artifact:${row.id}",
                    kind = TimelineKind.ARTIFACT,
                    title = row.title,
                    snippet = row.kind,
                    timestampMs = row.updatedAt,
                    target = TimelineTarget.Artifacts,
                )
            }
    }

    fun research(dao: ResearchRunDao): TimelineSource = TimelineSource { limit ->
        dao.recent(limit).map { row ->
            TimelineEvent(
                id = "research:${row.id}",
                kind = TimelineKind.RESEARCH,
                title = TimelineEvent.snippetOf(row.question, 90),
                snippet = row.status,
                timestampMs = row.updatedAt,
                target = TimelineTarget.Research,
            )
        }
    }

    fun runs(dao: AgentRunDao): TimelineSource = TimelineSource { limit ->
        dao.getRecent(limit).map { row ->
            TimelineEvent(
                id = "run:${row.id}",
                kind = TimelineKind.RUN,
                // The row used to render the raw per-kind domain id (a jobId:
                // timestamp pair, a workflow UUID). Humanize the kind; the domain id stays
                // available on the run detail page.
                title = row.kind.replace('_', ' ')
                    .replaceFirstChar { it.uppercase() } + " run",
                snippet = row.status,
                timestampMs = row.updatedAtMs,
                target = TimelineTarget.AgentRuns,
            )
        }
    }

    /**
     * The run row only stores the jobId; [jobName] resolves the display name
     * (the DI site wires the repository lookup). Falls back to a short id form when the job
     * row is gone, so the timeline never renders a bare UUID.
     */
    fun jobs(
        dao: ScheduledJobRunDao,
        jobName: suspend (String) -> String? = { null },
    ): TimelineSource = TimelineSource { limit ->
        val events = mutableListOf<TimelineEvent>()
        for (row in dao.recentAll(limit)) {
            val name = runCatching { jobName(row.jobId) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            events += TimelineEvent(
                id = "job:${row.id}",
                kind = TimelineKind.JOB,
                title = name ?: "Job ${row.jobId.take(8)}",
                snippet = (row.errorMessage?.take(120) ?: row.outcome) +
                    (me.rerere.rikkahub.service.runLateMinutes(row.scheduledAtMs, row.startedAtMs, row.outcome)
                        ?.let { " · ran ${me.rerere.rikkahub.service.formatLateness(it)} late" } ?: ""),
                timestampMs = row.finishedAtMs ?: row.startedAtMs,
                target = TimelineTarget.ScheduledJobs,
            )
        }
        events
    }
}
